package com.meew.service.verbatim;

import com.meew.repository.VerbatimRepository;
import com.meew.service.IndexingService;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 聚团 job 集成测试：reclusterContext 重盖 meta.engram（格式 / 幂等 / 客户端
 * meta 键保留 / 无向量行清陈旧团号）+ 脏会话扫描判据 + 服务端团号喂同团附带
 * （attachClusters 端到端）。stub embed 是 hash 噪音——分团语义不在此断言
 * （归算法 fixture 对拍与基准对拍闸门），这里断言机制不变量：10 行 / 软上限 7
 * ⇒ 至少 2 团、团号连号、团规模 ≤ 上限；2 行 ⇒ 恒 1 团（结构性，不依赖向量值）。
 * 类间共享库：只直调 reclusterContext 与过滤断言（不跑全局 sweep——他类上下文
 * 的客户端 engram 对脏扫描真实可见，全局 sweep 会按测试顺序改写其断言面）。
 */
public class VerbatimClusterJobTest extends AbstractPgTest {

    private static final Pattern ENGRAM_FMT = Pattern.compile("^/vb-cl-.+#e\\d+$");

    @Autowired
    JdbcTemplate db;
    @Autowired
    IndexingService indexing;
    @Autowired
    VerbatimClusterService clustering;
    @Autowired
    VerbatimRepository verbatimRepo;

    private String ctx() {
        String id = "/vb-cl-" + UUID.randomUUID();
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?, ?, ?, ?, ?)",
                id, "/root", "session", id, System.currentTimeMillis());
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<String> bulk(String ctxId, List<Map<String, Object>> rows) {
        Map<String, Object> resp = rest.postForObject(
                "/verbatim/bulk", Map.of("context_id", ctxId, "rows", rows), Map.class);
        return (List<String>) resp.get("vb_ids");
    }

    private Map<String, Object> row(String role, String text, Map<String, Object> meta) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("turn_role", role);
        m.put("text", text);
        if (meta != null) {
            m.put("meta", meta);
        }
        return m;
    }

    /** context 内 (seq, vb_id, engram) 序。 */
    private List<Map<String, Object>> seqRows(String ctxId) {
        return db.queryForList(
                "SELECT seq, vb_id, meta->>'engram' AS engram FROM memories_verbatim "
                        + "WHERE context_id = ? ORDER BY seq", ctxId);
    }

    @Test
    void reclusterWritesScopedContiguousEngramsWithinCap() {
        String s = ctx();
        bulk(s, List.of(
                row("user", "甲话题第一行：关于部署流水线的讨论", null),
                row("assistant", "甲话题第二行：流水线阶段与回滚", null),
                row("user", "乙话题第三行：换个话题聊数据库索引", null),
                row("assistant", "乙话题第四行：btree 与 gin 的取舍", null),
                row("user", "甲话题第五行：回到部署镜像构建", null),
                row("assistant", "乙话题第六行：索引膨胀与 vacuum", null),
                row("user", "甲话题第七行：镜像仓库选型", null),
                row("assistant", "乙话题第八行：查询计划走读", null),
                row("user", "甲话题第九行：构建缓存加速", null),
                row("assistant", "乙话题第十行：部分索引实践", null)));
        indexing.processBatch(100); // stub 向量化 → 全行 success + 向量行

        // 脏判据在场：success 行无 engram → 本会话入脏清单
        assertThat(verbatimRepo.clusteringDirtyContexts(200)).anyMatch(s::equals);

        int writes = clustering.reclusterContext(s);
        assertThat(writes).isEqualTo(10); // 全行首算全写

        List<Map<String, Object>> rows = seqRows(s);
        assertThat(rows).hasSize(10);
        Map<String, List<Integer>> byEngram = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String engram = (String) r.get("engram");
            assertThat(engram).as("seq=%s", r.get("seq")).matches(ENGRAM_FMT);
            assertThat(engram).as("团号带 context 前缀（跨会话唯一）").startsWith(s + "#e");
            byEngram.computeIfAbsent(engram, k -> new ArrayList<>())
                    .add(((Number) r.get("seq")).intValue());
        }
        // 团号连号 0..C-1（团序按首块时间）；团规模 ≤ 软上限 7 ⇒ 10 行至少 2 团
        List<Integer> ordinals = byEngram.keySet().stream()
                .map(e -> Integer.parseInt(e.substring(e.lastIndexOf('e') + 1))).sorted().toList();
        assertThat(ordinals).isEqualTo(java.util.stream.IntStream.range(0, ordinals.size()).boxed().toList());
        assertThat(byEngram.size()).isGreaterThanOrEqualTo(2);
        for (List<Integer> members : byEngram.values()) {
            assertThat(members.size()).isLessThanOrEqualTo(7);
        }

        // 幂等：二跑零写（diff-only）；脏清单不再含本会话
        List<Map<String, Object>> before = seqRows(s);
        assertThat(clustering.reclusterContext(s)).isZero();
        assertThat(seqRows(s)).isEqualTo(before);
        assertThat(verbatimRepo.clusteringDirtyContexts(200)).noneMatch(s::equals);
    }

    @Test
    void reclusterPreservesClientMetaKeysAndClearsStaleEngramOnUnvectorizedRows() {
        // 向量化行：客户端 meta 键保留、客户端 engram 被服务端口径重盖
        String sVec = ctx();
        bulk(sVec, List.of(row("user", "带客户端元数据的行：讨论缓存策略",
                Map.of("engram", "client-legacy", "turn", 7))));
        indexing.processBatch(100);
        assertThat(clustering.reclusterContext(sVec)).isEqualTo(1);
        Map<String, Object> m = db.queryForMap(
                "SELECT meta->>'engram' AS engram, meta->>'turn' AS turn "
                        + "FROM memories_verbatim WHERE context_id = ?", sVec);
        assertThat((String) m.get("engram")).startsWith(sVec + "#e").isNotEqualTo("client-legacy");
        assertThat(m.get("turn")).isEqualTo("7");

        // 无向量行（pending，未排空）：不参与建边、陈旧团号清除（防错附）
        String sPend = ctx();
        bulk(sPend, List.of(row("assistant", "无向量且带陈旧团号的行", Map.of("engram", "client-stale"))));
        assertThat(clustering.reclusterContext(sPend)).isEqualTo(1); // 清 1 行
        assertThat(db.queryForObject(
                "SELECT meta->>'engram' FROM memories_verbatim WHERE context_id = ?", String.class, sPend))
                .isNull();
        // pending 行不构成脏会话（脏判据 = success 且无 engram）
        assertThat(verbatimRepo.clusteringDirtyContexts(200)).noneMatch(sPend::equals);
    }

    @Test
    void serverEngramsFeedClusterAttachEndToEnd() {
        String s = ctx();
        bulk(s, List.of(
                row("user", "附带面端到端锚行：含独特检索词柚子酱", null),
                row("assistant", "同团成员行：不含检索词，只经团号附带现身", null)));
        indexing.processBatch(100);
        assertThat(clustering.reclusterContext(s)).isEqualTo(2);

        // 两行恒同团（候选边存在即连成单分量、规模 2 ≤ 7——结构性，不依赖向量值）
        List<String> engrams = seqRows(s).stream().map(r -> (String) r.get("engram")).distinct().toList();
        assertThat(engrams).hasSize(1);

        // 检索命中锚行 + clusters=1 → 同团附带成员行（服务端团号喂活的附带面）
        @SuppressWarnings("unchecked")
        ResponseEntity<Map<String, Object>> r = (ResponseEntity<Map<String, Object>>) (ResponseEntity<?>) rest
                .getForEntity(
                        "/verbatim/search?q={q}&context_id={c}&scope=self&min_score=0.5&clusters=1",
                        Map.class, "柚子酱", s);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) r.getBody().get("results");
        assertThat(results).hasSize(1);
        assertThat(results.get(0).get("text")).isEqualTo("附带面端到端锚行：含独特检索词柚子酱");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> clusters = (List<Map<String, Object>>) r.getBody().get("clusters");
        assertThat(clusters).hasSize(1);
        assertThat(clusters.get(0).get("cluster")).isEqualTo(engrams.get(0));
        @SuppressWarnings("unchecked")
        List<String> docs = (List<String>) clusters.get(0).get("docs");
        assertThat(docs).containsExactly("同团成员行：不含检索词，只经团号附带现身");
    }
}
