package com.meew.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 强化族（分档）：search 命中（查询档 0.6→0.65）/ get body 面取用（强档 0.6→0.70），
 * load-context 预注入（非恒注入区）与 doc 面不强化；恒注入区注入强化（弱档 0.6→0.602，
 * 冷却窗内幂等、不 bump updated_at——见 ambientReinforceCooldownAndNoUpdatedAtBump）。
 * 门槛口径（准入双条件）：证据分（vector+fulltext）≥ min_score，
 * 或词项命中数 ≥ min_matched_terms；先验不抬门槛
 * ——微弱词面交叠（词界填充形如 "␣␣r"）不再入围、不再被误强化（原病例回归见
 * faintTrgmOverlapRowIsNotReinforcedBySearch）。零交叠隔离（首法夹具）仍保留作干净基线。
 */
public class ReinforceTest extends LifecycleHarness {

    @Test
    void searchAndFunctionReinforceLoadContextDoesNot() {
        ctx("/lc-r1", "/root", "session");
        String isId = rec("/lc-r1", "lc-r1-is", "reinforce search probe text", null, null);
        String fnId = rec("/lc-r1", "lc-v1-fn", "unrelated carrier content",
                "(define (lc-v1-fn x)\n  x)", null);

        rest.getForObject("/memories/search?q={q}&context_id={c}", Map.class,
                "reinforce search probe text", "/lc-r1");
        rest.getForObject("/memories/get?context_id={c}&name={n}&facet=body&kind=defn", Map.class, "/lc-r1", "lc-v1-fn");
        rest.getForObject("/memories/load-context?context_id={c}", Map.class, "/lc-r1");

        assertThat(((Number) itemMeta(isId).get("activation")).doubleValue())
                .isCloseTo(0.65, org.assertj.core.data.Offset.offset(1e-9)); // 0.6+查询档 0.05，search 命中一次
        assertThat(((Number) itemMeta(fnId).get("activation")).doubleValue())
                .isCloseTo(0.70, org.assertj.core.data.Offset.offset(1e-9)); // 0.6+取用档 0.10，body 命中一次
    }

    @Test
    void ambientReinforceCooldownAndNoUpdatedAtBump() {
        ctx("/lc-r4", "/root", "project");
        String id = rec("/lc-r4", "lc-r4-is", "ambient reinforce probe", null, null);
        backdate(id, 5 * DAY); // 给 updated_at 一个可判读的旧值（bump 与否可观察）
        long oldUpdatedAt = db.queryForObject(
                "SELECT updated_at FROM memories WHERE mem_id = ?", Long.class, id);

        lifecycle.reinforceAmbient(List.of(id)); // 首次注入强化
        assertThat(((Number) itemMeta(id).get("activation")).doubleValue())
                .as("注入档 0.6→0.602（弱档 0.002）")
                .isCloseTo(0.602, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(itemMeta(id)).containsKey("last_ambient_ms");
        assertThat(db.queryForObject("SELECT updated_at FROM memories WHERE mem_id = ?", Long.class, id))
                .as("注入不 bump updated_at（被注入非被使用）").isEqualTo(oldUpdatedAt);

        lifecycle.reinforceAmbient(List.of(id)); // 冷却窗内第二次：幂等不动
        assertThat(((Number) itemMeta(id).get("activation")).doubleValue())
                .as("冷却窗内重复注入强化被 SQL 过滤：不再 +δ")
                .isCloseTo(0.602, org.assertj.core.data.Offset.offset(1e-9));

        db.update("UPDATE memories SET meta = jsonb_set(meta, '{last_ambient_ms}', to_jsonb(?::bigint)) WHERE mem_id = ?",
                now() - 2 * DAY, id); // 回拨冷却起点（> 24h 缺省冷却）
        lifecycle.reinforceAmbient(List.of(id));
        assertThat(((Number) itemMeta(id).get("activation")).doubleValue())
                .as("冷却窗过后再注入：再 +δ")
                .isCloseTo(0.604, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(db.queryForObject("SELECT updated_at FROM memories WHERE mem_id = ?", Long.class, id))
                .as("冷却过后仍不 bump updated_at").isEqualTo(oldUpdatedAt);
    }

    @Test
    void faintTrgmOverlapRowIsNotReinforcedBySearch() { // 原病例回归：词界填充三元组微弱交叠（"r1"↔"reinforce" 共享 "␣␣r"，sim≈0.016）不再入围——search 不误强化无关行
        ctx("/lc-r2", "/root", "session");
        String isId = rec("/lc-r2", "lc-r2-is", "reinforce search probe text", null, null);
        String fnId = rec("/lc-r2", "lc-r2-fn", "unrelated carrier content",
                "(define (lc-r2-fn x)\n  x)", null);

        rest.getForObject("/memories/search?q={q}&context_id={c}", Map.class,
                "reinforce search probe text", "/lc-r2");

        assertThat(((Number) itemMeta(isId).get("activation")).doubleValue())
                .isCloseTo(0.65, org.assertj.core.data.Offset.offset(1e-9)); // 真证据命中照常 +δ
        assertThat(itemMeta(fnId).containsKey("activation"))
                .as("微弱交叠行证据分不足 min_score：不入围、不强化（activation 仍缺省未落值）")
                .isFalse();
    }

    @Test
    void searchWithReinforceFalseSkipsReinforcement() { // 评测/诊断读路径：reinforce=false 命中不落 activation（库状态不变）
        ctx("/lc-r3", "/root", "session");
        String isId = rec("/lc-r3", "lc-r3-is", "reinforce search probe text", null, null);

        var hits = rest.getForObject("/memories/search?q={q}&context_id={c}&reinforce={r}", Map.class,
                "reinforce search probe text", "/lc-r3", "false");

        assertThat(((java.util.List<?>) hits.get("results")))
                .as("reinforce=false 只关强化副作用，检索结果不受影响")
                .isNotEmpty();
        assertThat(itemMeta(isId).containsKey("activation"))
                .as("reinforce=false：命中不强化（activation 缺省未落值）")
                .isFalse();
    }
}
