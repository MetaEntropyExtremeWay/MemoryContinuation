package com.meew.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 晋升族：scan 过滤边界（严格大于层阈值；非 session / 未知 ctx 400）、
 * promote 克隆语义（activation 重置 0.6、剥生命周期字段、promoted_from 溯源、
 * value 原样、meta 自定义字段原样、源行即逻辑销毁（status=destroyed + 墓碑
 * promoted_to 成环 + outbox delete）、幂等（源行已退役按 not active 跳过；目标层
 * 同名查重跳过）、逐条审计（promoted=true / skipped=false）。治理 REVIEW 路径见 PromotionReviewTest
 * （独立上下文注入策略）。共享库注意：目标 /root/main 跨方法共享，探针名
 * 独立前缀隔离；unevaluated 断言只做包含 / 排除与相对次序，不做穷尽。
 */
public class PromotionTest extends LifecycleHarness {

    // bump(memId, activation)：LifecycleHarness 共用版（SQL 直改物理键）

    private String metaField(String memId, String key) {
        return db.queryForObject("SELECT meta->>'" + key + "' FROM memories WHERE mem_id = ?", String.class, memId);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> promote(Object body) {
        return (Map<String, Object>) rest.postForObject("/lifecycle/promote", body, Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> results(Map<String, Object> promoteResp) {
        return (List<Map<String, Object>>) promoteResp.get("results");
    }

    // ---------------------------------------------------------------- scan 边界

    @Test
    void scanFiltersStrictlyAboveLayerThreshold() {
        String c = "/pm-scan";
        ctx(c, "/root", "session");
        String above = rec(c, "pm-scan-above", "scan probe doc above", "(define (pm-scan-above x)\n  x)", null);
        String exact = rec(c, "pm-scan-exact", "scan probe doc exact", "(define (pm-scan-exact x)\n  x)", null);
        String below = rec(c, "pm-scan-below", "scan probe doc below", "(define (pm-scan-below x)\n  x)", null);
        String fresh = rec(c, "pm-scan-fresh", "scan probe doc fresh", null, null); // 无 activation 字段（缺省 0.6）
        bump(above, 0.71);
        bump(exact, 0.7);
        bump(below, 0.69);

        @SuppressWarnings("unchecked")
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject(
                "/lifecycle/promotion-scan", Map.of("context_id", c), Map.class);
        assertThat(resp.get("layer")).isEqualTo("session");
        assertThat(((Number) resp.get("threshold")).doubleValue()).isEqualTo(0.7);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) resp.get("candidates");
        // 严格大于：恰在线上（0.7，session 层校准值）不算候选；缺省 0.6 / 线下均不出
        assertThat(candidates.stream().map(m -> (String) m.get("mem_id")))
                .containsExactly(above);
        assertThat(((Number) candidates.get(0).get("activation")).doubleValue()).isEqualTo(0.71);
        assertThat(candidates.get(0)).containsKey("doc"); // doc 全文（评估侧要完整语义）
        assertThat(fresh).isNotNull();
    }

    @Test
    void scanRejectsNonSessionAndUnknownContext() {
        String p = "/pm-proj";
        ctx(p, "/root", "project");
        assertThat(rest.postForEntity("/lifecycle/promotion-scan", Map.of("context_id", p), Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.postForEntity("/lifecycle/promotion-scan", Map.of("context_id", "/pm-no-such"), Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.postForEntity("/lifecycle/promotion-scan", Map.of(), Map.class)
                .getStatusCode().value()).isEqualTo(400); // 缺 context_id
    }

    // ---------------------------------------------------------------- promote 克隆语义

    @Test
    void promoteClonesWithResetAndLineage() {
        ensureDefaultTarget();
        String c = "/pm-clone";
        ctx(c, "/root", "session");
        String src = rec(c, "pm-clone-fn", "clone probe doc", "(define (pm-clone-fn x)\n  (* x x))", null);
        // 源行带高 activation 与生命周期脏字段——克隆都要剥 / 重置
        db.update("UPDATE memories SET meta = meta || "
                + "'{\"activation\":0.92,\"sig\":\"pm-clone-fn(x)\",\"failed_count\":2,\"deprecated\":true,\"last_decay_ms\":123}'::jsonb "
                + "WHERE mem_id = ?", src);

        Map<String, Object> resp = promote(Map.of("mem_ids", List.of(src)));
        assertThat(resp.get("target")).isEqualTo("/root/main");
        Map<String, Object> item = results(resp).get(0);
        assertThat(item.get("status")).isEqualTo("promoted");
        assertThat(item.get("name")).isEqualTo("pm-clone-fn");
        String clone = (String) item.get("new_mem_id");
        assertThat(clone).isNotEqualTo(src);

        assertThat(db.queryForObject(
                "SELECT context_id FROM memories WHERE mem_id = ?", String.class, clone))
                .isEqualTo("/root/main");
        assertThat(db.queryForObject(
                "SELECT value FROM memories WHERE mem_id = ?", String.class, clone))
                .isEqualTo("(define (pm-clone-fn x)\n  (* x x))"); // body 原样
        assertThat(db.queryForObject(
                "SELECT version FROM memories WHERE mem_id = ?", Integer.class, clone)).isEqualTo(1);
        assertThat(metaField(clone, "activation")).isEqualTo("0.6"); // 重置起步分
        assertThat(metaField(clone, "promoted_from")).isEqualTo(src); // 溯源
        assertThat(metaField(clone, "sig")).isEqualTo("pm-clone-fn(x)"); // 自定义 meta 字段随克隆原样
        assertThat(metaField(clone, "failed_count")).isNull(); // 生命周期字段剥净
        assertThat(metaField(clone, "deprecated")).isNull();
        assertThat(metaField(clone, "last_decay_ms")).isNull();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Integer.class, clone)).isEqualTo(1); // 克隆进向量索引管线

        // 源行即退役（与克隆同事务逻辑销毁）：status 翻转、墓碑 promoted_to 与新行 promoted_from
        // 成环、原 meta 保留（只翻状态加溯源键，不剥内容）、outbox delete 进队（向量清理管线）
        assertThat(db.queryForObject(
                "SELECT status FROM memories WHERE mem_id = ?", String.class, src)).isEqualTo("destroyed");
        assertThat(metaField(src, "promoted_to")).isEqualTo(clone);
        assertThat(metaField(src, "activation")).isEqualTo("0.92");
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'delete'",
                Integer.class, src)).isEqualTo(1);

        // 全读面退场（status 键统一过滤）：消费面按名下钻（facet=doc）沿链无活行 → 404，不命中墓碑
        assertThat(rest.getForEntity(
                "/memories/get?context_id=/pm-clone&name=pm-clone-fn&facet=doc", Map.class)
                .getStatusCode().value()).isEqualTo(404);
        // 治理面按 id 仍可定位墓碑（复活通路保留；load_context/search 的 destroyed 排除由
        // 既有 LoadContextTest.destroyedExcluded / SearchTest 同键锁定）
        assertThat(rest.getForEntity(
                "/memories/get?mem_id=" + src + "&facet=doc", Map.class)
                .getStatusCode().value()).isEqualTo(200);

        // 逐条审计：promoted=true，记源 mem_id 与目标 context
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'promote' AND mem_id = ? AND context_id = '/root/main' AND hit = true",
                Integer.class, src)).isEqualTo(1);
    }

    @Test
    void promoteIdempotentOnNameConflict() {
        ensureDefaultTarget();
        String c = "/pm-idem";
        ctx(c, "/root", "session");
        String src = rec(c, "pm-idem-fn", "idem probe doc", "(define (pm-idem-fn x)\n  x)", null);
        // 第二个同名源：同链同名会被 recording upsert 挡（乐观锁），用独立 session 链
        ctx(c + "-2", "/root", "session");
        String src2 = rec(c + "-2", "pm-idem-fn", "idem probe doc sibling", "(define (pm-idem-fn y)\n  y)", null);

        // 首次：promoted
        Map<String, Object> first = results(promote(Map.of("mem_ids", List.of(src)))).get(0);
        assertThat(first.get("status")).isEqualTo("promoted");

        // 同 mem 再 promote：源行已随首次晋升逻辑销毁 → skipped（不复活墓碑，同已销毁行口径）
        Map<String, Object> again = results(promote(Map.of("mem_ids", List.of(src)))).get(0);
        assertThat(again.get("status")).isEqualTo("skipped");
        assertThat(again.get("reason")).isEqualTo("memory not found or not active");
        assertThat(again).doesNotContainKey("new_mem_id");
        // 不同源同名：目标层同名查重 → skipped（目标层的名是权威，不用新内容覆盖）
        Map<String, Object> sibling = results(promote(Map.of("mem_ids", List.of(src2)))).get(0);
        assertThat(sibling.get("status")).isEqualTo("skipped");
        assertThat(sibling.get("reason")).isEqualTo("name already exists in target");
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories WHERE context_id = '/root/main' AND name = 'pm-idem-fn'",
                Integer.class)).isEqualTo(1);
        // skipped 也留审计（hit=false）
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'promote' AND mem_id = ? AND hit = false",
                Integer.class, src2)).isEqualTo(1);

        // 批内重复 id：去重后单条结果
        assertThat(results(promote(Map.of("mem_ids", List.of(src, src))))).hasSize(1);

        // 参数校验：缺 mem_ids / 未知 target
        assertThat(rest.postForEntity("/lifecycle/promote", Map.of(), Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.postForEntity("/lifecycle/promote",
                        Map.of("mem_ids", List.of(src), "target", "/pm-no-such"), Map.class)
                .getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void promoteUnnamedIsHasNoKeyAndDestroyedSourceSkips() {
        ensureDefaultTarget();
        String c = "/pm-is";
        ctx(c, "/root", "session");
        String is1 = rec(c, null, "unnamed is probe one", null, null);
        String gone = rec(c, "pm-is-gone", "destroyed source probe", "(define (pm-is-gone x)\n  x)", null);
        rest.postForEntity("/memories/destroy", Map.of("mem_id", gone), Map.class);

        Map<String, Object> unnamed = results(promote(Map.of("mem_ids", List.of(is1)))).get(0);
        assertThat(unnamed.get("status")).isEqualTo("promoted"); // 无名行无键可撞
        // 已销毁源：跳过回报（不复活 tombstone）
        Map<String, Object> destroyed = results(promote(Map.of("mem_ids", List.of(gone)))).get(0);
        assertThat(destroyed.get("status")).isEqualTo("skipped");
        assertThat(destroyed.get("reason")).isEqualTo("memory not found or not active");
    }

    // ---------------------------------------------------------------- 会话评估标

    @Test
    void sessionEvaluatedMarkDrivesUnevaluatedList() {
        String s1 = "/pm-ev-1", s2 = "/pm-ev-2", s3 = "/pm-ev-empty", p = "/pm-ev-proj";
        ctx(s1, "/root", "session");
        ctx(s2, "/root", "session");
        ctx(s3, "/root", "session");
        ctx(p, "/root", "project");
        rec(s1, "pm-ev-1-is", "eval mark probe one", null, null);
        rec(s2, "pm-ev-2-is", "eval mark probe two", null, null);
        db.update("UPDATE contexts SET created_at = 100 WHERE context_id = ?", s1);
        db.update("UPDATE contexts SET created_at = 200 WHERE context_id = ?", s2);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sessions = (List<Map<String, Object>>) rest.getForObject(
                "/lifecycle/unevaluated-sessions?limit=100", List.class); // 显式放开截断：共享库有他类遗留 session，缺省 20 可能切掉本测试探针
        List<String> ids = sessions.stream().map(m -> (String) m.get("context_id")).toList();
        assertThat(ids).contains(s1, s2); // 有内容且未标的 session 在列
        assertThat(ids).doesNotContain(s3, p); // 空 session 与非 session 层不列
        assertThat(ids.indexOf(s1)).isLessThan(ids.indexOf(s2)); // created_at 升序（接力按时间先后）
        Map<String, Object> row1 = sessions.stream()
                .filter(m -> s1.equals(m.get("context_id"))).findFirst().orElseThrow();
        assertThat(((Number) row1.get("memories")).intValue()).isEqualTo(1);

        // 打标幂等：重复 mark 不报错、evaluated_at 不变
        @SuppressWarnings("unchecked")
        Map<String, Object> marked = (Map<String, Object>) rest.postForObject(
                "/lifecycle/session-evaluated", Map.of("context_id", s1), Map.class);
        Long at = ((Number) marked.get("evaluated_at")).longValue();
        @SuppressWarnings("unchecked")
        Map<String, Object> remark = (Map<String, Object>) rest.postForObject(
                "/lifecycle/session-evaluated", Map.of("context_id", s1), Map.class);
        assertThat(((Number) remark.get("evaluated_at")).longValue()).isEqualTo(at);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> after = (List<Map<String, Object>>) rest.getForObject(
                "/lifecycle/unevaluated-sessions?limit=100", List.class); // 同上：放开截断防遗留行挤掉探针
        assertThat(after.stream().map(m -> (String) m.get("context_id")))
                .doesNotContain(s1).contains(s2); // 已评估的退出候选

        // 校验：未知 ctx 打标 400；limit 越界 400
        assertThat(rest.postForEntity("/lifecycle/session-evaluated",
                        Map.of("context_id", "/pm-no-such"), Map.class).getStatusCode().value()).isEqualTo(400);
        assertThat(rest.getForEntity("/lifecycle/unevaluated-sessions?limit=0", Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.getForEntity("/lifecycle/unevaluated-sessions?limit=101", Map.class)
                .getStatusCode().value()).isEqualTo(400);
    }
}
