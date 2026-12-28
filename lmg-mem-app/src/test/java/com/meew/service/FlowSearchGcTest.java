package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * flow 资产检索与 GC 面：search 三路召回收录 flow（meta 目录字段外带、kind 过滤
 * 收 flow 入四值）、运营下架（flow_status=deprecated）全召回路退场、load-context
 * 整类排除（预注入面钉死断言）、GC 双管线分轨——flow 不走 activation 阈值管线，
 * candidate 超 TTL 销毁且 stable / 活动引用 / 新近验证的行各自保留。
 * 类内用例独立 name（fsg- 前缀）。
 */
public class FlowSearchGcTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    @Autowired
    LifecycleService lifecycle;

    /** 夹具隔离 context（project 层，独立链 parent=null）：与 FlowKindTest 的 /f-flow 同款
     *  隔离理由——不在任何测试 session 链上，也别往共享链尾插行；自成链顶还让恒注入区只有
     *  本类的行（挂在 /root 下会被别的测试留在 root 层的 is 行挤出区宽——root 层排在前）。
     *  project 层同时让 GC 测试的治理裁决走 ALLOW 路径（root 层全类型永不自动 GC）。 */
    private static final String CTX = "/f-flow-sg";

    @BeforeEach
    void ensureCtx() {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) "
                + "VALUES (?,?,?,?,0) ON CONFLICT (context_id) DO NOTHING", CTX, null, "project", CTX);
    }

    @Test
    void searchRecallsFlowWithDirectoryMetaAndKindFilter() {
        createFlow("fsg-alpha", "扫描目录并导出接口清单骨架", "(task \"t\" (code input.root))");

        // 全文路召回（CJK bigram 交叠；min_score=0 归因探针口径拿门槛前候选）
        List<Map<String, Object>> hits = results(search("接口清单骨架", null));
        assertThat(hits).anySatisfy(h -> {
            assertThat(h.get("name")).isEqualTo("fsg-alpha");
            assertThat(h.get("kind")).isEqualTo("flow");
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) h.get("meta");
            assertThat(m.get("slots")).isEqualTo(List.of("root"));
            assertThat(m.get("flow_status")).isEqualTo("candidate");
            assertThat((String) m.get("signature_hash")).matches("[0-9a-f]{16}");
        });

        // kind=flow 过滤收录新值：命中面有 flow；kind=is 过滤下 flow 不出（谓词在 SQL 层）
        assertThat(names(results(search("fsg-alpha", "flow")))).contains("fsg-alpha");
        assertThat(names(results(search("fsg-alpha", "is")))).doesNotContain("fsg-alpha");
    }

    @Test
    void deprecatedFlowExcludedFromAllRecallPaths() {
        createFlow("fsg-dep", "骨灰级孤本流程描述", "(task \"t\" (code input.x))");
        db.update("UPDATE memories SET meta = jsonb_set(meta, '{flow_status}', '\"deprecated\"'::jsonb) "
                + "WHERE context_id = ? AND name = ?", CTX, "fsg-dep");

        // 全文路与 name 精确路都不出（appendScope 单点收口三路；min_score=0 全收下面
        // 仍缺席才是真排除——排序沉底不是排除）
        assertThat(names(results(search("骨灰级孤本", null)))).doesNotContain("fsg-dep");
        assertThat(names(results(search("fsg-dep", null)))).doesNotContain("fsg-dep");

        // 对照：手工灌入缺 flow_status 的脏行不当下架（COALESCE 按 candidate——
        // 与 GC 候选同款兜底；写面恒落 candidate，此钉 NULL 传播行为）
        createFlow("fsg-null", "无状态键的脏行流程", "(task \"t\" (code input.x))");
        db.update("UPDATE memories SET meta = meta - 'flow_status' "
                + "WHERE context_id = ? AND name = ?", CTX, "fsg-null");
        assertThat(names(results(search("fsg-null", null)))).contains("fsg-null");
    }

    @Test
    void loadContextExcludesFlowEntirely() {
        createFlow("fsg-lc", "流程不该被预注入面看到", "(task \"t\" (code input.x))");
        // 对照组：同链 is 行要出——排除谓词只杀 flow 整类，不误伤事实
        ResponseEntity<Map<String, Object>> isv = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of("context_id", CTX, "doc", "事实行该被预注入")),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(isv.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/load-context?context_id=" + CTX + "&topk=32", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> res = zone(r, "results");
        List<Map<String, Object>> amb = zone(r, "ambient");
        assertThat(res).extracting(h -> h.get("kind")).doesNotContain("flow");
        assertThat(amb).extracting(h -> h.get("kind")).doesNotContain("flow"); // 恒注入区只收 is（kind 白名单），flow 恒不进
        assertThat(names(res)).doesNotContain("fsg-lc");
        assertThat(names(amb)).doesNotContain("fsg-lc");
        // 对照组按 doc 断言（is 行无名）：排除面只杀 flow，不误伤事实行
        assertThat(amb).anySatisfy(h ->
                assertThat(String.valueOf(h.get("doc"))).contains("事实行该被预注入"));
    }

    @Test
    void sweepFlowGcDiscriminatesByStatusTtlAndReferences() {
        createFlow("fsg-gc-stale", "过期候选应销毁", "(task \"t\" (code input.x))");
        createFlow("fsg-gc-fresh", "新近候选保留", "(task \"t\" (code input.x))");
        createFlow("fsg-gc-stable", "稳定资产保留", "(task \"t\" (code input.x))");
        createFlow("fsg-gc-refs", "被引用候选保留", "(task \"t\" (code input.x))");
        createFlow("fsg-gc-holder", "引用方资产", "(task \"t\" (code input.x))");

        long stale = System.currentTimeMillis() - 40L * 86_400_000; // TTL 缺省 30 天，40 天前必超
        backdate("fsg-gc-stale", stale);
        backdate("fsg-gc-stable", stale);
        backdate("fsg-gc-refs", stale);
        db.update("UPDATE memories SET meta = jsonb_set(meta, '{flow_status}', '\"stable\"'::jsonb) "
                + "WHERE context_id = ? AND name = ?", CTX, "fsg-gc-stable");
        // 活动引用：holder 的 meta.links 指向 fsg-gc-refs（dependentIds 全库反查同口径）
        db.update("UPDATE memories SET meta = jsonb_set(meta, '{links}', to_jsonb(ARRAY[?]::text[])) "
                        + "WHERE mem_id = ?", memIdOf("fsg-gc-refs"), memIdOf("fsg-gc-holder"));

        lifecycle.sweep(); // AbstractPgTest 已关调度，直调（衰减/收尸照跑——只断言 flow 行为）

        assertThat(statusOf("fsg-gc-stale")).isNotEqualTo("active");   // candidate 超 TTL → 销毁
        assertThat(statusOf("fsg-gc-fresh")).isEqualTo("active");      // 未超 TTL → 保留
        assertThat(statusOf("fsg-gc-stable")).isEqualTo("active");     // stable → 永不自动销毁
        assertThat(statusOf("fsg-gc-refs")).isEqualTo("active");       // 活动引用 → 反查拦截
    }

    // ---------------------------------------------------------------- 夹具与工具

    private void createFlow(String name, String doc, String value) {
        ResponseEntity<Map<String, Object>> r = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of("context_id", CTX, "kind", "flow", "name", name,
                        "doc", doc, "value", value)),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** 检索探针：min_score=0（拿门槛前候选——排除断言在全收面仍缺席才成立）+ 不强化（不动夹具）。 */
    private ResponseEntity<Map<String, Object>> search(String q, String kind) {
        String url = "/memories/search?q={q}&context_id={c}&min_score=0&reinforce=false"
                + (kind != null ? "&kind={k}" : "");
        Object[] vars = kind != null ? new Object[]{q, CTX, kind} : new Object[]{q, CTX};
        return rest.exchange(url, HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, vars);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> results(ResponseEntity<Map<String, Object>> r) {
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("results");
    }

    /** load-context 双区响应取区（search 响应只有 results 单区，走上面那个 helper）。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> zone(ResponseEntity<Map<String, Object>> r, String key) {
        return (List<Map<String, Object>>) r.getBody().get(key);
    }

    private static List<Object> names(List<Map<String, Object>> hits) {
        return hits.stream().map(h -> h.get("name")).toList();
    }

    private String memIdOf(String name) {
        return db.queryForObject("SELECT mem_id FROM memories WHERE context_id = ? AND name = ?",
                String.class, CTX, name);
    }

    private String statusOf(String name) {
        return db.queryForObject("SELECT status FROM memories WHERE context_id = ? AND name = ?",
                String.class, CTX, name);
    }

    private void backdate(String name, long at) {
        db.update("UPDATE memories SET meta = jsonb_set(meta, '{last_verified_at}', to_jsonb(?::bigint)) "
                + "WHERE context_id = ? AND name = ?", at, CTX, name);
    }
}
