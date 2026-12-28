package com.meew.service;

import com.meew.support.TestPg;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 检索融合缺省态（weighted）端到端分派测试：独立 context 不带任何 verbatim 覆写
 * ——量产缺省（fusion=weighted，权重 0.40/0.60）经真实 HTTP 面生效。
 * 两阶段确定性：A（向量路未索引——worker 关、outbox 未消费，vs=0）融合分可精确
 * 断言：词面满分行 = 0.60×1.0（按权重封顶，不再一票满分）；B（stub 向量入库）
 * 同文本同向量、异文本近正交（cosine ≈ 0±0.02）→ 0.15+0.6×vec 锁在 0.15 窄带。
 * max 回拨位的满分语义由共享基座（AbstractPgTest 钉 fusion=max）与
 * VerbatimScopeLockTest 承担；缺省值与 fail-fast 在 VerbatimPropertiesTest。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "logging.file.name=")
public class VerbatimFusionTest {

    @Autowired
    protected TestRestTemplate rest;
    @Autowired
    JdbcTemplate db;
    @Autowired
    IndexingService indexing;

    @DynamicPropertySource
    static void testDatasource(DynamicPropertyRegistry registry) {
        TestPg.ensureRunning();
        registry.add("spring.datasource.url", TestPg::jdbcUrl);
        registry.add("spring.datasource.username", () -> TestPg.USER);
        registry.add("spring.datasource.password", () -> TestPg.USER);
        registry.add("lmg.mem.worker.enabled", () -> "false");
        registry.add("lmg.mem.lifecycle.enabled", () -> "false");
        registry.add("lmg.mem.verbatim.gc-enabled", () -> "false");
        registry.add("lmg.mem.token", () -> "");
        // Embed 闸门（同 AbstractPgTest）：B 阶段按 stub 向量语义断言（异文本近正交
        // cosine≈0），真 embed 会让「完全无关行」吃到语义相似分破窗——钉死免疫 env 泄漏。
        registry.add("lmg.mem.embed.provider", () -> "stub");
        registry.add("lmg.mem.embed.required", () -> "false");
    }

    /** 独立 context 节点（挂指定父下）。 */
    private String ctx(String parent, String layer) {
        String id = "/vb-fu-" + UUID.randomUUID();
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?, ?, ?, ?, ?)",
                id, parent, layer, id, System.currentTimeMillis());
        return id;
    }

    private void bulk(String ctxId, List<Map<String, Object>> rows) {
        rest.postForObject("/verbatim/bulk", Map.of("context_id", ctxId, "rows", rows), Map.class);
    }

    private Map<String, Object> row(String role, String text, Long ts) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("turn_role", role);
        m.put("text", text);
        if (ts != null) {
            m.put("ts", ts);
        }
        return m;
    }

    /** GET 查询（位置模板变量展开，CJK 参数安全编码）。 */
    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> get(String path, Map<String, Object> params) {
        StringBuilder url = new StringBuilder(path);
        List<Object> vals = new ArrayList<>();
        int i = 0;
        for (Map.Entry<String, Object> e : params.entrySet()) {
            url.append(i == 0 ? "?" : "&").append(e.getKey()).append("={v").append(i).append('}');
            vals.add(String.valueOf(e.getValue()));
            i++;
        }
        return rest.getForEntity(url.toString(), Map.class, vals.toArray());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> results(Map<String, Object> resp) {
        return (List<Map<String, Object>>) resp.get("results");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> searchOk(Map<String, Object> params) {
        ResponseEntity<Map> r = get("/verbatim/search", params);
        assertThat(r.getStatusCode().value()).as("search %s", params).isEqualTo(200);
        return r.getBody();
    }

    @Test
    void weightedDefaultCapsFulltextAndBoundsVectorContribution() {
        String s = ctx("/root", "session");
        bulk(s, List.of(
                row("user", "周报的分组键要改成部门编码", 1000L),
                row("user", "周报的图表换成折线图", 2000L),
                row("user", "完全无关的话题行", 3000L)));

        // 阶段 A：向量路未索引（vs=0）——词面满分行融合分精确 0.15，无关行两路皆 0
        Map<String, Object> a = searchOk(new LinkedHashMap<>(Map.of(
                "q", "周报", "context_id", s, "scope", "self", "min_score", "0.05")));
        assertThat(results(a)).extracting(h -> h.get("text"))
                .containsExactlyInAnyOrder("周报的分组键要改成部门编码", "周报的图表换成折线图");
        for (Map<String, Object> h : results(a)) {
            assertThat(((Number) h.get("score")).doubleValue())
                    .as("词面满分行 = fulltextWeight×1.0，向量路 0").isCloseTo(0.60, within(0.001));
        }

        // 阶段 A 向量路未索引：融合分封顶 0.60，0.7 闸全空（max 形态词面满分恒 1.0 全过——分派判别）
        assertThat(results(searchOk(new LinkedHashMap<>(Map.of(
                "q", "周报", "context_id", s, "scope", "self", "min_score", "0.7"))))).isEmpty();

        // 阶段 B：stub 向量入库（异文本近正交）——0.60+0.4×vec 仍在 0.60 窄带内
        indexing.processBatch(100);
        Map<String, Object> b = searchOk(new LinkedHashMap<>(Map.of(
                "q", "周报", "context_id", s, "scope", "self", "min_score", "0.05")));
        assertThat(results(b)).extracting(h -> h.get("text"))
                .containsExactlyInAnyOrder("周报的分组键要改成部门编码", "周报的图表换成折线图");
        for (Map<String, Object> h : results(b)) {
            assertThat(((Number) h.get("score")).doubleValue())
                    .as("向量路有贡献但不越权").isCloseTo(0.60, within(0.05));
        }

        // 阶段 A 向量路 0 → 0.60 < 0.9 恒空（max 形态满分 1.0 会命中——分派判别）
        assertThat(results(searchOk(new LinkedHashMap<>(Map.of(
                "q", "周报", "context_id", s, "scope", "self", "min_score", "0.9"))))).isEmpty();
    }

    @Test
    void equalScoreTieBreaksByTsDesc() {
        String s = ctx("/root", "session");
        bulk(s, List.of(
                row("user", "周报的分组键要改成部门编码", 1000L),
                row("user", "周报的图表换成折线图", 2000L)));

        // 阶段 A 同分（两行词面皆满分、向量路皆 0 → 0.60 并列）：并列新行优先（ts DESC）
        Map<String, Object> r = searchOk(new LinkedHashMap<>(Map.of(
                "q", "周报", "context_id", s, "scope", "self", "min_score", "0.05")));
        assertThat(results(r)).extracting(h -> h.get("text"))
                .containsExactly("周报的图表换成折线图", "周报的分组键要改成部门编码");
        assertThat(((Number) results(r).get(0).get("ts")).longValue()).isEqualTo(2000L);
        assertThat(((Number) results(r).get(1).get("ts")).longValue()).isEqualTo(1000L);
        indexing.processBatch(100); // 收尾排空
    }
}
