package com.meew.service;

import com.meew.config.LifecycleProperties;
import com.meew.config.ScheduleProperties;
import com.meew.repository.SchedRunRepository;
import com.meew.repository.ContextRepository;
import com.meew.repository.LifecycleRepository;
import com.meew.repository.MemoryRepository;
import com.meew.repository.OutboxRepository;

import com.meew.service.policy.LifecyclePolicy;
import com.meew.service.policy.MemView;
import com.meew.service.policy.PolicyParams;
import com.meew.service.schedule.ScheduleDefinitionPolicy;
import com.meew.service.schedule.ScheduleEdgeService;
import com.meew.service.schedule.ScheduleListView;
import com.meew.service.schedule.ScheduleRuntimeService;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * sweep 直调族：增量衰减（last_decay_ms 基准不重复复合；root 整层 exempt
 * 不衰减、project/session 全类型用进废退）+ 阈值 GC（低于阈销毁含 outbox
 * delete；root 层 exempt 永不自动 GC；被依赖行跳过；治理插件可否决裁决）。
 */
public class SweepTest extends LifecycleHarness {

    @Test
    void decayReducesStoredActivationIncrementally() {
        ctx("/lc-d1", "/root", "session");
        String id = rec("/lc-d1", "lc-d1", "decay probe doc", null, null);
        assertThat(itemMeta(id).containsKey("activation")).isFalse(); // 未维护前不落值（读侧缺省 0.6）

        backdate(id, 10 * DAY);
        lifecycle.sweep();
        double decayed = ((Number) itemMeta(id).get("activation")).doubleValue();
        assertThat(decayed).isLessThan(0.2); // session decay-days=3：10 天 → 0.6×exp(-10/3)≈0.02

        lifecycle.sweep(); // 紧接着再来一轮：增量基准（last_decay_ms），不得重复按全 Δt 复合衰减
        double again = ((Number) itemMeta(id).get("activation")).doubleValue();
        assertThat(again).isBetween(decayed * 0.99, decayed);
    }

    @Test
    void rootExemptNothingDecaysSessionDefnDecays() {
        String rootIs = rec("/root", "lc-root-is-d", "root is decay probe", null, null);
        String rootFn = rec("/root", "lc-root-fn", "root defn decay probe",
                "(define (lc-root-fn x)\n  x)", null);
        ctx("/lc-d2", "/root", "session");
        String sessFn = rec("/lc-d2", "lc-sess-fn", "session defn decay probe",
                "(define (lc-sess-fn x)\n  x)", null);
        backdate(rootIs, 10 * DAY);
        backdate(rootFn, 10 * DAY);
        backdate(sessFn, 10 * DAY);

        lifecycle.sweep();
        assertThat(itemMeta(rootIs).get("activation")).as("root 整层 exempt：is 不衰减").isNull();
        assertThat(itemMeta(rootFn).get("activation")).as("root 整层 exempt：defn 不衰减").isNull();
        assertThat(((Number) itemMeta(sessFn).get("activation")).doubleValue())
                .as("session 层 defn 参与衰减").isLessThan(0.2);
    }

    @Test
    void gcExpungesIsBelowThreshold() {
        ctx("/lc-g1", "/root", "session");
        String id = rec("/lc-g1", "lc-g1", "gc probe doc", null, null);
        bump(id, 0.005);

        int n = lifecycle.sweep();

        assertThat(n).isGreaterThanOrEqualTo(1);
        Map<String, Object> item = rest.exchange("/memories/get?mem_id={m}&facet=doc", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, id).getBody();
        assertThat(item.get("status")).isEqualTo("destroyed"); // 留审计行（状态翻转），物理清的是向量
        Integer events = db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'delete'",
                Integer.class, id);
        assertThat(events).isEqualTo(1);
    }

    @Test
    void rootIsNeverAutoGcdEvenBelowThreshold() { // root 整层 exempt（管理员治理面）：is/defn 跌破阈值都不销毁
        String rootIs = rec("/root", "lc-root-is", "root is gc probe", null, null);
        String rootFn = rec("/root", "lc-root-fn-g", "root defn gc probe",
                "(define (lc-root-fn-g x)\n  x)", null);
        bump(rootIs, 0.005);
        bump(rootFn, 0.005);

        lifecycle.sweep();

        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, rootIs).get("status"))
                .as("root 层 is 跌破阈值不 GC").isEqualTo("active");
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, rootFn).get("status"))
                .as("root 层 defn 跌破阈值不 GC").isEqualTo("active");
    }

    @Test
    void projectDefnParticipatesInGcButDependentsProtected() {
        ctx("/lc-g2p", "/root", "project");
        ctx("/lc-g2s", "/root", "session");
        String projFn = rec("/lc-g2p", "lc-g2-fn", "project defn gc probe",
                "(define (lc-g2-fn x)\n  x)", null);
        String victim = rec("/lc-g2s", "lc-g2-v", "gc dependent victim", null, null);
        String holder = rec("/lc-g2s", "lc-g2-dep", "gc dependent holder", null,
                Map.of("links", List.of(victim)));
        bump(projFn, 0.005);
        bump(victim, 0.005);
        bump(holder, 0.9); // 保活依赖行：远离 GC 线，断言只考 victim 的依赖保护

        lifecycle.sweep();

        // project 层 defn：全类型用进废退（旧 kind 豁免已退役）→ 低于阈销毁；
        // 被依赖行：依赖反查跳过
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, projFn).get("status"))
                .as("project 层 defn 参与用进废退：跌破阈值销毁").isEqualTo("destroyed");
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, victim).get("status"))
                .as("被依赖行跳过 GC").isEqualTo("active");
    }

    @Test
    void policyStubCanVetoExpunge() { // 治理插件顶替：直构 LifecycleService 挂全否决策略
        ctx("/lc-g3", "/root", "session");
        String id = rec("/lc-g3", "lc-g3", "policy veto probe", null, null);
        bump(id, 0.005);

        LifecyclePolicy denyAll = new LifecyclePolicy() {
            @Override public LifecyclePolicy.Decision decidePromotion(MemView mem, String fromLayer, String toLayer) {
                return LifecyclePolicy.Decision.DENY;
            }
            @Override public LifecyclePolicy.Decision decideExpunge(MemView mem, String layer) {
                return LifecyclePolicy.Decision.DENY;
            }
            @Override public LifecyclePolicy.Decision decideForget(MemView mem) {
                return LifecyclePolicy.Decision.DENY;
            }
            @Override public PolicyParams params(String layer) {
                return new PolicyParams(null, null, null, null, null, null);
            }
        };
        LifecycleService stub = new LifecycleService(new LifecycleRepository(db), new MemoryRepository(db),
                new OutboxRepository(db), new ContextRepository(db), json, denyAll,
                new LifecycleProperties(null, null, null, null, null, null, null, null, null), tx, new ReviewService(db),
                new ScheduleService(
                        new ScheduleListView(new MemoryRepository(db), json),
                        new ScheduleDefinitionPolicy(new MemoryRepository(db), new ContextRepository(db), json),
                        new ScheduleRuntimeService(new MemoryRepository(db), new SchedRunRepository(db),
                                json, new ScheduleProperties(null, null),
                                new ScheduleDefinitionPolicy(new MemoryRepository(db), new ContextRepository(db), json)),
                        new ScheduleEdgeService(new MemoryRepository(db), new SchedRunRepository(db), json,
                                new ScheduleDefinitionPolicy(new MemoryRepository(db), new ContextRepository(db), json))));
        stub.sweep();

        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, id).get("status"))
                .isEqualTo("active");
    }
}
