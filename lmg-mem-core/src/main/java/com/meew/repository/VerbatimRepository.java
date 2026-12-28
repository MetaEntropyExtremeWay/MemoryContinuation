package com.meew.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * memories_verbatim（原文层主表）数据访问。写路径：bulk 追加（VerbatimService
 * 事务内调用）+ 聚团维护写口（meta.engram 重盖 / 清除，VerbatimClusterService
 * 内部维护、无对外 API 面）；消费侧（textById / emb 标记族）归 IndexingService；
 * 读路径（三路召回 / 时间序 / 同团附带 / 聚团取数）归 VerbatimSearchService /
 * VerbatimClusterService。词面列（search_terms / search_head）由库端触发器维护，
 * 应用侧不写。
 * <p>
 * 召回 SQL 镜像 {@link SearchRepository} 的三路形态（向量 halfvec 表达式距离 /
 * 词面 GIN contains / trgm KNN 补足），但作用域谓词换向：条目面沿链闭包向上
 * （chainIds），原文面按 scope 自选（self = 单 context / descendants = treeIds
 * 子树闭包），且无 status / kind / schedule / flow 排除——原文行无生命周期状态，
 * 活着即候选，死了即删行。
 */
@Repository
public class VerbatimRepository {

    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};

    /** 行全形状（search 候选装配与 recent 时间序共用；meta 参与排序的键 = engram）。 */
    public record Row(String vbId, String contextId, int seq, long ts, String turnRole,
                      String text, Map<String, Object> meta) {}

    /** 全文路单行结果：fsim 融合分 + matched（词项实测命中数）——同条目面形状。 */
    public record FtHit(double fsim, int matched) {
        public static final FtHit NONE = new FtHit(0, 0);
    }

    /** TTL 清扫计数（verbatim_vec 经 FK 级联不单列）。 */
    public record ExpiredCounts(int rows, int outboxes) {}

    /** 聚团取数行：已存向量（无向量行 null——不参与建边、目标团号为空）+ 现有团号。 */
    public record ClusteringRow(String vbId, int seq, String text, String engram, double[] emb) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public VerbatimRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 追加一行（seq 由调用方在事务内以 maxSeq+1 续接赋值；metaJson 调用方序列化）。 */
    public void insert(String vbId, String contextId, int seq, long ts, String turnRole,
                       String text, String metaJson, long now) {
        jdbc.update("""
                INSERT INTO memories_verbatim
                  (vb_id, context_id, seq, ts, turn_role, text, meta, emb_status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 'pending', ?)
                """, vbId, contextId, seq, ts, turnRole, text, metaJson, now);
    }

    /** context 内当前最大 seq（空表返 0）——bulk 续接起点。 */
    public int maxSeq(String contextId) {
        Integer n = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seq), 0) FROM memories_verbatim WHERE context_id = ?",
                Integer.class, contextId);
        return n == null ? 0 : n;
    }

    /** 行正文（消费侧重读现状而非事件载荷——行已被 GC 删除则空表，防僵尸复活）。 */
    public List<Map<String, Object>> textById(String vbId) {
        return jdbc.queryForList("SELECT text FROM memories_verbatim WHERE vb_id = ?", vbId);
    }

    /** 向量落库成功标记（emb_status + 模型名，换模型对账用）。 */
    public void markEmbSuccess(String vbId, String model) {
        jdbc.update("UPDATE memories_verbatim SET emb_status = 'success', emb_model = ? WHERE vb_id = ?",
                model, vbId);
    }

    /** 向量失败标记。 */
    public void markEmbFailed(String vbId) {
        jdbc.update("UPDATE memories_verbatim SET emb_status = 'failed' WHERE vb_id = ?", vbId);
    }

    /**
     * 向量路：无向量行（未索引 / 失败）不进候选；halfvec 表达式距离与 HNSW 表达式
     * 索引同口径才能走索引（同条目面解法）。vecLiteral 由调用方算好（同一 SQL 用两次）。
     */
    public Map<String, Double> vectorScores(String vecLiteral, List<String> scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(vecLiteral);
        StringBuilder sql = new StringBuilder("""
                SELECT v.vb_id, 1 - (v.embedding::halfvec(2560) <=> ?::halfvec(2560)) AS sim
                FROM verbatim_vec v JOIN memories_verbatim m ON m.vb_id = v.vb_id
                WHERE m.context_id IN (""");
        appendScope(sql, params, scope);
        sql.append(" ORDER BY v.embedding::halfvec(2560) <=> ?::halfvec(2560) LIMIT ?");
        params.add(vecLiteral);
        params.add(limit);
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(sql.toString(), params.toArray())) {
            out.put((String) r.get("vb_id"), ((Number) r.get("sim")).doubleValue());
        }
        return out;
    }

    /**
     * 全文路：GREATEST(trgm 相似度, 词项包含率)，匹配面 = 触发器维护的 search_terms /
     * search_head。两步取数同条目面：词面包含先行，query 含 ASCII 字母数字且词面
     * 候选不足 limit 才补 trgm KNN（search_head 前 400 字符，GiST 行恒在页上限内）。
     * 0 分不进候选。
     */
    public Map<String, FtHit> fulltextScores(String terms, String qOriginal, boolean trgm,
                                             List<String> scope, int limit) {
        Map<String, FtHit> out = new LinkedHashMap<>();
        for (Map<String, Object> r : termHits(terms, scope, limit)) {
            out.put((String) r.get("vb_id"),
                    new FtHit(((Number) r.get("fsim")).doubleValue(), ((Number) r.get("matched")).intValue()));
        }
        if (!trgm || out.size() >= limit) {
            return out; // 纯中文 similarity 恒 0；词面候选已满不再补模糊路
        }
        int nTerms = terms.split(" ", -1).length;
        Map<String, FtHit> merged = new LinkedHashMap<>(out);
        for (Map<String, Object> r : trgmHits(terms, qOriginal, scope, limit)) {
            String id = (String) r.get("vb_id");
            double sim = ((Number) r.get("sim")).doubleValue();
            int matched = ((Number) r.get("matched")).intValue();
            double fsim = Math.max(sim, matched / (double) nTerms);
            FtHit prev = merged.get(id);
            if (prev != null) { // KNN 行可能同时是词面命中行：取两侧更优
                fsim = Math.max(fsim, prev.fsim());
                matched = Math.max(matched, prev.matched());
            }
            merged.put(id, new FtHit(fsim, matched));
        }
        return topN(merged, limit);
    }

    /** 词面包含：逐词项 GIN contains 探测 + 聚合计数（fsim = 命中词项数 / 词项总数）。 */
    private List<Map<String, Object>> termHits(String terms, List<String> scope, int limit) {
        StringBuilder sql = new StringBuilder("""
                WITH terms AS (SELECT lower(t) AS t FROM unnest(string_to_array(?, ' ')) AS t)
                SELECT m.vb_id, count(*) AS matched,
                       count(*)::float / (SELECT count(*) FROM terms) AS fsim
                FROM memories_verbatim m JOIN terms t ON m.search_terms @> ARRAY[t]
                WHERE m.context_id IN (""");
        List<Object> params = new ArrayList<>();
        params.add(terms);
        appendScope(sql, params, scope);
        sql.append(" GROUP BY m.vb_id ORDER BY fsim DESC, m.vb_id LIMIT ?");
        params.add(limit);
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    /** trgm 模糊补足：search_head 距离序 KNN top-limit，相似度与词面命中数一并带回。 */
    private List<Map<String, Object>> trgmHits(String terms, String qOriginal,
                                               List<String> scope, int limit) {
        StringBuilder sql = new StringBuilder("""
                WITH terms AS (SELECT lower(t) AS t FROM unnest(string_to_array(?, ' ')) AS t)
                SELECT m.vb_id, similarity(m.search_head, ?) AS sim,
                       (SELECT count(*) FROM terms WHERE m.search_terms @> ARRAY[t]) AS matched
                FROM memories_verbatim m
                WHERE m.context_id IN (""");
        List<Object> params = new ArrayList<>();
        params.add(terms);
        params.add(qOriginal); // 精确相似度（pg_trgm 内部归大小写）
        appendScope(sql, params, scope);
        sql.append(" AND m.search_head IS NOT NULL ORDER BY m.search_head <-> ?::text LIMIT ?");
        params.add(qOriginal); // KNN 距离序
        params.add(limit);
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    /** 融合后截断：按 (fsim DESC, vb_id) 取前 limit 个非零分（同条目面排序口径）。 */
    private static Map<String, FtHit> topN(Map<String, FtHit> merged, int limit) {
        return merged.entrySet().stream()
                .filter(e -> e.getValue().fsim() > 0)
                .sorted(Comparator.<Map.Entry<String, FtHit>>comparingDouble(e -> -e.getValue().fsim())
                        .thenComparing(Map.Entry::getKey))
                .limit(limit)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                        (a, b) -> a, LinkedHashMap::new));
    }

    /** 候选装配：id 集 → 全行（各路召回合流后的统一取行；排序在 service）。 */
    public List<Row> rowsByIds(Set<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>(ids);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                        SELECT vb_id, context_id, seq, ts, turn_role, text, meta::text AS meta_json
                        FROM memories_verbatim WHERE vb_id IN (%s)""".formatted(placeholders(ids.size())),
                params.toArray());
        return rows.stream().map(this::toRow).toList();
    }

    /** 时间序读面：scope 内最新 n 行，升序返回（时间序注入直用，不再倒腾）。
     *  内层倒序截断（最新 n）、外层正序（旧→新）＝会话回放序。 */
    public List<Row> recentRows(List<String> scope, int n) {
        List<Object> params = new ArrayList<>(scope);
        params.add(n);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                        SELECT vb_id, context_id, seq, ts, turn_role, text, meta::text AS meta_json FROM (
                          SELECT * FROM memories_verbatim WHERE context_id IN (%s)
                          ORDER BY ts DESC, context_id DESC, seq DESC LIMIT ?
                        ) t ORDER BY t.ts ASC, t.context_id ASC, t.seq ASC""".formatted(placeholders(scope.size())),
                params.toArray());
        return rows.stream().map(this::toRow).toList();
    }

    /** 同团行直查（meta.engram 团号精确匹配，非相似检索——相似度不进裁决位）：
     *  作用域同检索面，成员序 = (context_id, seq) 会话回放序。 */
    public List<Row> clusterRows(List<String> scope, List<String> engrams) {
        if (engrams.isEmpty()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT vb_id, context_id, seq, ts, turn_role, text, meta::text AS meta_json FROM memories_verbatim WHERE context_id IN (");
        appendScope(sql, params, scope);
        sql.append(" AND meta->>'engram' IN (").append(placeholders(engrams.size())).append(")");
        params.addAll(engrams);
        sql.append(" ORDER BY context_id, seq");
        return jdbc.queryForList(sql.toString(), params.toArray()).stream().map(this::toRow).toList();
    }

    /** 聚团取数：context 全体行按 seq 序（= 会话回放序 = 聚团块序）。LEFT JOIN
     *  而非 INNER——无向量行也带回（其目标团号为空，重算时清掉陈旧团号防错附）。
     *  向量经 ::text 文本往返读取（同写入面 Vectors.literal 的无驱动依赖口径）。 */
    public List<ClusteringRow> contextRowsForClustering(String contextId) {
        return jdbc.queryForList("""
                        SELECT m.vb_id, m.seq, m.text, m.meta->>'engram' AS engram,
                               v.embedding::text AS vec
                        FROM memories_verbatim m LEFT JOIN verbatim_vec v ON v.vb_id = m.vb_id
                        WHERE m.context_id = ? ORDER BY m.seq""",
                        contextId)
                .stream().map(r -> new ClusteringRow(
                        (String) r.get("vb_id"),
                        ((Number) r.get("seq")).intValue(),
                        (String) r.get("text"),
                        (String) r.get("engram"),
                        parseVec((String) r.get("vec"))))
                .toList();
    }

    /** 脏会话扫描：有已向量化但未聚团行（success 且无 engram）的 context 有序清单。
     *  聚团完成后 success 行恒有团号，该条件即「未聚团」的精确判据；向量化重试
     *  迟到成功 / 新行到达都会重新置脏。 */
    public List<String> clusteringDirtyContexts(int limit) {
        return jdbc.queryForList("""
                        SELECT DISTINCT context_id FROM memories_verbatim
                        WHERE emb_status = 'success' AND (meta->>'engram') IS NULL
                        ORDER BY context_id LIMIT ?""",
                String.class, limit);
    }

    /** 聚团团号重盖：jsonb_set 只动 engram 键，其余 meta 键原样保留（客户端写入的
     *  turn / batch 等不被聚团维护冲掉）。 */
    public int setEngram(String vbId, String engram) {
        return jdbc.update("""
                UPDATE memories_verbatim
                SET meta = jsonb_set(COALESCE(meta, '{}'::jsonb), '{engram}', to_jsonb(?::text))
                WHERE vb_id = ?""", engram, vbId);
    }

    /** 聚团团号清除：行退出聚团域（向量缺失）时防陈旧团号错附；键不存在则
     *  no-op（返回 0——幂等重算的 diff 判据依赖返回值如实）。存在性探测用
     *  jsonb_exists 函数形式——jsonb 的 ? 操作符与 JDBC 占位符撞车。 */
    public int clearEngram(String vbId) {
        return jdbc.update(
                "UPDATE memories_verbatim SET meta = meta - 'engram' "
                        + "WHERE vb_id = ? AND jsonb_exists(meta, 'engram')",
                vbId);
    }

    /** vector 文本表示 → double[]（'[1.5,2.5]' 形；空向量防御位返空数组）。 */
    private static double[] parseVec(String vecText) {
        if (vecText == null) {
            return null;
        }
        String s = vecText.trim();
        if (s.startsWith("[")) {
            s = s.substring(1);
        }
        if (s.endsWith("]")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isBlank()) {
            return new double[0];
        }
        String[] parts = s.split(",");
        double[] out = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Double.parseDouble(parts[i].trim());
        }
        return out;
    }

    /** TTL 过期硬删：verbatim_outbox 先清、行后删（verbatim_vec 经 FK 级联）；
     *  锚 created_at（服务端写入口径）。返回各自删除行数供审计日志。 */
    public ExpiredCounts deleteExpired(long cutoff) {
        int outboxes = jdbc.update(
                "DELETE FROM verbatim_outbox WHERE vb_id IN (SELECT vb_id FROM memories_verbatim WHERE created_at < ?)",
                cutoff);
        int rows = jdbc.update("DELETE FROM memories_verbatim WHERE created_at < ?", cutoff);
        return new ExpiredCounts(rows, outboxes);
    }

    /** 作用域 IN 条件追加（SQL 与参数同步；scope = self 单点 / descendants 子树闭包）。 */
    private static void appendScope(StringBuilder sql, List<Object> params, List<String> scope) {
        sql.append(placeholders(scope.size())).append(")");
        params.addAll(scope);
    }

    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }

    private Row toRow(Map<String, Object> r) {
        return new Row(
                (String) r.get("vb_id"), (String) r.get("context_id"),
                ((Number) r.get("seq")).intValue(), ((Number) r.get("ts")).longValue(),
                (String) r.get("turn_role"), (String) r.get("text"),
                fromJson((String) r.get("meta_json")));
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
