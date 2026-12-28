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
 * 检索读路径 SQL：三路召回（向量 / 全文 / name 精确）+ 候选行装配。
 * SQL 只管作用域过滤（context 链闭包 + 可选 kind）与各路 top-N 候选；
 * 融合公式、准入门槛、排序在 SearchService（公式单点）。
 * 候选行形状 {@link Candidate} 由 search 与 load-context 共用（同一 JOIN、同四信号）。
 */
@Repository
public class SearchRepository {

    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};

    /** 候选行（mem 基本列 + 直属 context 的 id 与 layer + 创建时间 + meta 里参与排序的五个信号）。
     *  value 只进域层不出序列化边界——search 响应白名单（value 不外带）由 Hit 承担；
     *  候选带 value 供派生 defn 调用签名（sig），注入面 funcall 参数名无须模型猜。
     *  contextId / createdAt 由 load-context 的恒注入区排序用（所在层在链上的位置、层内创建先后）。 */
    public record Candidate(String memId, String name, String kind, String doc, String value,
                            Map<String, Object> meta, int version, long updatedAt, String layer,
                            double activation, double trust, boolean reviewed, boolean deprecated,
                            boolean superseded, String contextId, long createdAt) {}

    /** 全文路单行结果：fsim 融合分 + matched（query 词项在匹配面的 strpos 实测命中数，门槛用）。 */
    public record FtHit(double fsim, int matched) {
        public static final FtHit NONE = new FtHit(0, 0);
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public SearchRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * 向量路：无向量行（未索引 / 失败）不进候选；halfvec 表达式距离与既有 HNSW 表达式
     * 索引同口径才能走索引。vecLiteral 由调用方算好（同一向量 SQL 里用两次）。
     */
    public Map<String, Double> vectorScores(String vecLiteral, List<String> chain, String kind, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT v.mem_id, 1 - (v.embedding::halfvec(2560) <=> ?::halfvec(2560)) AS sim
                FROM memories_vec v JOIN memories m ON m.mem_id = v.mem_id
                WHERE m.status = 'active' AND m.context_id IN (""");
        List<Object> params = new ArrayList<>();
        params.add(vecLiteral);
        appendScope(sql, params, chain, kind);
        sql.append(" ORDER BY v.embedding::halfvec(2560) <=> ?::halfvec(2560) LIMIT ?");
        params.add(vecLiteral);
        params.add(limit);
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(sql.toString(), params.toArray())) {
            out.put((String) r.get("mem_id"), ((Number) r.get("sim")).doubleValue());
        }
        return out;
    }

    /**
     * 全文路：GREATEST(trgm 相似度, 词项包含率)，匹配面 = 预计算列
     * search_text / search_terms / search_head（触发器维护，查询时零拼接、
     * 零全串 lower、零 strpos 扫长文）。两步取数：
     * ① 词面包含——逐词项 GIN contains 探测 + GROUP BY 计数（CJK 单字/bigram 与
     * 拉丁整词 token 的数组成员判定即子串判定；无名行数组为空恒不命中），按
     * (fsim DESC, mem_id) 截 limit；
     * ② trgm 模糊补足——仅当 query 含 ASCII 字母数字（trgm=true，判定在调用方
     * SearchService.hasTrgmSource）且 ① 候选不足 limit（词面薄＝词项罕见/错拼，
     * 正是模糊路的目标场景）才走：search_head（前 400 字符，GiST 索引行恒在
     * 8KB 上限内）距离序 KNN top-limit，与词面分 GREATEST 融合。词面候选已满时
     * 跳过：富词面 query 的 KNN 走查是固定 ~百毫秒级的肥索引遍历（与 limit 无关），
     * 换来的只是进不了准入的低相似填充行。terms 已按空白拆词、CJK 展开 bigram、
     * 拉丁按非字母数字切段（SearchService.expandQueryTerms，与触发器的数组切法
     * 同口径）。name 并入匹配面：技能名是 funcall 的钥匙，用户按名字片段找
     * （"celsius" 匹配 name "celsius->fahrenheit"）；英文错拼由 ② 兜底。
     * 0 分不进候选。
     */
    public Map<String, FtHit> fulltextScores(String terms, String qOriginal, boolean trgm,
                                             List<String> chain, String kind, int limit) {
        Map<String, FtHit> out = new LinkedHashMap<>();
        for (Map<String, Object> r : termHits(terms, chain, kind, limit)) {
            out.put((String) r.get("mem_id"),
                    new FtHit(((Number) r.get("fsim")).doubleValue(), ((Number) r.get("matched")).intValue()));
        }
        if (!trgm || out.size() >= limit) {
            return out; // 纯中文 similarity 恒 0；词面候选已满不再补模糊路
        }
        int nTerms = terms.split(" ", -1).length;
        Map<String, FtHit> merged = new LinkedHashMap<>(out);
        for (Map<String, Object> r : trgmHits(terms, qOriginal, chain, kind, limit)) {
            String id = (String) r.get("mem_id");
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
    private List<Map<String, Object>> termHits(String terms, List<String> chain, String kind, int limit) {
        StringBuilder sql = new StringBuilder("""
                WITH terms AS (SELECT lower(t) AS t FROM unnest(string_to_array(?, ' ')) AS t)
                SELECT m.mem_id, count(*) AS matched,
                       count(*)::float / (SELECT count(*) FROM terms) AS fsim
                FROM memories m JOIN terms t ON m.search_terms @> ARRAY[t]
                WHERE m.status = 'active' AND m.context_id IN (""");
        List<Object> params = new ArrayList<>();
        params.add(terms);
        appendScope(sql, params, chain, kind);
        sql.append(" GROUP BY m.mem_id ORDER BY fsim DESC, m.mem_id LIMIT ?");
        params.add(limit);
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    /** trgm 模糊补足：search_head 距离序 KNN top-limit，相似度与词面命中数一并带回。 */
    private List<Map<String, Object>> trgmHits(String terms, String qOriginal,
                                               List<String> chain, String kind, int limit) {
        StringBuilder sql = new StringBuilder("""
                WITH terms AS (SELECT lower(t) AS t FROM unnest(string_to_array(?, ' ')) AS t)
                SELECT m.mem_id, similarity(m.search_text, ?) AS sim,
                       (SELECT count(*) FROM terms WHERE m.search_terms @> ARRAY[t]) AS matched
                FROM memories m
                WHERE m.status = 'active' AND m.context_id IN (""");
        List<Object> params = new ArrayList<>();
        params.add(terms);
        params.add(qOriginal); // 精确相似度（pg_trgm 内部归大小写）
        appendScope(sql, params, chain, kind);
        sql.append(" AND m.search_head IS NOT NULL ORDER BY m.search_head <-> ?::text LIMIT ?");
        params.add(qOriginal); // KNN 距离序
        params.add(limit);
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    /** 融合后截断：按 (fsim DESC, mem_id) 取前 limit 个非零分（SQL 单条时的同口径排序）。 */
    private static Map<String, FtHit> topN(Map<String, FtHit> merged, int limit) {
        return merged.entrySet().stream()
                .filter(e -> e.getValue().fsim() > 0)
                .sorted(Comparator.<Map.Entry<String, FtHit>>comparingDouble(e -> -e.getValue().fsim())
                        .thenComparing(Map.Entry::getKey))
                .limit(limit)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                        (a, b) -> a, LinkedHashMap::new));
    }

    /** name 精确路：完全相等（区分大小写，Racket 符号语义）。 */
    public List<String> nameMatches(List<String> qs, List<String> chain, String kind) {
        StringBuilder sql = new StringBuilder(
                "SELECT m.mem_id FROM memories m WHERE m.status = 'active' AND m.context_id IN (");
        List<Object> params = new ArrayList<>();
        appendScope(sql, params, chain, kind);
        sql.append(" AND m.name IN (").append(placeholders(qs.size())).append(")");
        params.addAll(qs);
        return jdbc.queryForList(sql.toString(), String.class, params.toArray());
    }

    /** 候选装配：id 集 → 全列候选行（search 三路合流后的统一取行）。 */
    public List<Candidate> candidatesByIds(Set<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>(ids);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                        SELECT m.mem_id, m.name, m.kind, m.doc, m.value, m.meta::text AS meta_json,
                               m.version, m.updated_at, c.layer, m.context_id, m.created_at
                        FROM memories m JOIN contexts c ON c.context_id = m.context_id
                        WHERE m.mem_id IN (%s)""".formatted(placeholders(ids.size())),
                params.toArray());
        return rows.stream().map(this::toCandidate).toList();
    }

    /** 链上全部 active 行（load-context 预注入用——无候选机制，要的正是「都有哪些」）。
     *  定时任务隔离与检索三路同谓词：任务条目不进预注入面；flow 整类排除——
     *  资产不是事实（预注入是「可用资源」列举，flow 目录卡片的召回注入走 search 面）。
     *  域清单遗留行（cognitive=domain-summary）同 appendScope 谓词退场：退役写形的
     *  存量数据不进预注入（聚合面已改读时现拼）。 */
    public List<Candidate> chainCandidates(List<String> chain) {
        List<Object> params = new ArrayList<>(chain);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                        SELECT m.mem_id, m.name, m.kind, m.doc, m.value, m.meta::text AS meta_json,
                               m.version, m.updated_at, c.layer, m.context_id, m.created_at
                        FROM memories m JOIN contexts c ON c.context_id = m.context_id
                        WHERE m.status = 'active' AND m.context_id IN (%s)
                          AND NOT jsonb_exists(m.meta, 'schedule')
                          AND COALESCE(m.meta->>'cognitive', '') <> 'domain-summary'
                          AND m.kind IN ('is', 'defn', 'funcall')""".formatted(placeholders(chain.size())),
                params.toArray());
        return rows.stream().map(this::toCandidate).toList();
    }

    private Candidate toCandidate(Map<String, Object> r) {
        Map<String, Object> meta = fromJson((String) r.get("meta_json"));
        return new Candidate(
                (String) r.get("mem_id"), (String) r.get("name"), (String) r.get("kind"),
                (String) r.get("doc"), (String) r.get("value"), meta,
                ((Number) r.get("version")).intValue(),
                ((Number) r.get("updated_at")).longValue(),
                (String) r.get("layer"),
                doubleValue(meta.get("activation"), 0.6), // activation 由强化 / 衰减 job 维护，缺省取晋升重置值
                doubleValue(meta.get("trust"), 0.0),
                truthy(meta.get("reviewed")),
                truthy(meta.get("deprecated")),
                nonBlank(meta.get("superseded_by")),
                (String) r.get("context_id"),
                ((Number) r.get("created_at")).longValue());
    }

    /** 作用域条件（context 链闭包 + 可选 kind + 定时任务隔离 + flow 下架排除 + 域清单遗留退场），
     *  SQL 与参数同步追加。
     *  任务条目（meta 带 schedule 键）是待周期执行的指令，不进任何自动注入面——
     *  与 chainCandidates 同一谓词；管理查询走 /scheds 过滤面不经语义检索。
     *  运营下架的 flow（flow_status=deprecated）不进任何召回路：下架即全读面退场，
     *  不能占 top-N 席位后再被排序沉底（三路召回共此谓词，一处收口）。
     *  flow_status 缺省按 candidate（与 GC 候选同款脏行兜底——NULL 不当作下架）。
     *  域清单遗留行（cognitive=domain-summary）是已退役写形的存量数据：聚合面改
     *  读时现拼（meta.domain 全等拉成员）后清单本体既不再产出也不再消费——不进
     *  任何召回路与预注入面（GC 豁免照旧保档，治理面可达）。 */
    private static void appendScope(StringBuilder sql, List<Object> params, List<String> chain, String kind) {
        sql.append(placeholders(chain.size())).append(")");
        params.addAll(chain);
        if (kind != null) {
            sql.append(" AND m.kind = ?");
            params.add(kind);
        }
        sql.append(" AND NOT jsonb_exists(m.meta, 'schedule')");
        sql.append(" AND NOT (m.kind = 'flow' AND COALESCE(m.meta->>'flow_status', 'candidate') = 'deprecated')");
        sql.append(" AND COALESCE(m.meta->>'cognitive', '') <> 'domain-summary'");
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

    private static double doubleValue(Object o, double dflt) {
        return o instanceof Number n ? n.doubleValue() : dflt;
    }

    private static boolean truthy(Object o) {
        return Boolean.TRUE.equals(o) || "true".equalsIgnoreCase(String.valueOf(o));
    }

    /** meta 软引用值非空字符串即生效（superseded_by = 替代它的新值名；写入面在客户端对账流，服务端只认键）。 */
    private static boolean nonBlank(Object o) {
        return o instanceof String s && !s.isBlank();
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
