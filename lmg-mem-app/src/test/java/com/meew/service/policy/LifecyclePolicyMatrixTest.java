package com.meew.service.policy;

import com.meew.config.LifecycleProperties;
import com.meew.service.policy.impl.DefaultLifecyclePolicy;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 生命周期配置矩阵纯单测（无 PG / 无 Spring 上下文）：(layer,kind) 覆盖合并语义
 * （{@link PolicyParams#forKind} 单源）+ 恒注入区冻结护栏（违反拒启）。
 * 集成面（sweep 按格驱动 / 分档强化 SQL）在 LifecycleHarness 族（SweepTest /
 * LayerTypeMatrixTest / ReinforceTest）。
 */
public class LifecyclePolicyMatrixTest {

    private static PolicyParams layer(Object... kv) {
        // 测试面便捷构造：键值对 → PolicyParams（经紧凑构造器兜底缺省）
        Double decay = null, gc = null;
        Integer failed = null;
        Boolean exempt = null;
        Map<String, PolicyParams.KindOverride> kinds = null;
        for (int i = 0; i < kv.length; i += 2) {
            switch ((String) kv[i]) {
                case "decay" -> decay = (Double) kv[i + 1];
                case "gc" -> gc = (Double) kv[i + 1];
                case "failed" -> failed = (Integer) kv[i + 1];
                case "exempt" -> exempt = (Boolean) kv[i + 1];
                case "kinds" -> {
                    @SuppressWarnings("unchecked")
                    Map<String, PolicyParams.KindOverride> m = (Map<String, PolicyParams.KindOverride>) kv[i + 1];
                    kinds = m;
                }
            }
        }
        return new PolicyParams(null, decay, gc, failed, exempt, kinds);
    }

    @Test
    void forKindFallsBackToLayerDefaultsWhenNoOverride() {
        PolicyParams p = layer("decay", 180.0);
        assertThat(p.forKind("is")).isSameAs(p); // 无覆盖格：层缺省原样
        assertThat(p.forKind("defn").decayDays()).isEqualTo(180.0);
    }

    @Test
    void forKindNonNullFieldsOverrideLayerDefaults() {
        PolicyParams p = new PolicyParams(null, 180.0, 0.01, 5, false,
                Map.of("defn", new PolicyParams.KindOverride(365.0, null, null, true)));
        PolicyParams defn = p.forKind("defn");
        assertThat(defn.decayDays()).as("覆盖格非空字段胜出").isEqualTo(365.0);
        assertThat(defn.exempt()).as("覆盖格可单点恢复豁免").isTrue();
        assertThat(defn.gcThreshold()).as("覆盖格 null 字段沿用层缺省").isEqualTo(0.01);
        assertThat(defn.maxFailedCount()).isEqualTo(5);
        PolicyParams is = p.forKind("is");
        assertThat(is.decayDays()).as("无覆盖的 kind 不受影响").isEqualTo(180.0);
        assertThat(is.exempt()).isFalse();
    }

    @Test
    void decideExpungeReadsResolvedExempt() {
        LifecycleProperties props = new LifecycleProperties(null, null, null, null, null, null,
                null, null, Map.of(
                        "session", layer(),
                        "project", layer(),
                        "root", layer("exempt", true),
                        "default", layer()));
        DefaultLifecyclePolicy policy = new DefaultLifecyclePolicy(props);

        assertThat(policy.decideExpunge(
                new MemView("m1", "/c", "is", "n", "project", 0.005, Map.of()), "project"))
                .as("project is 参与用进废退").isEqualTo(LifecyclePolicy.Decision.ALLOW);
        assertThat(policy.decideExpunge(
                new MemView("m2", "/c", "defn", "n", "project", 0.005, Map.of()), "project"))
                .as("project defn 参与用进废退（旧 kind 硬编码豁免已退役）")
                .isEqualTo(LifecyclePolicy.Decision.ALLOW);
        assertThat(policy.decideExpunge(
                new MemView("m3", "/c", "is", "n", "root", 0.005, Map.of()), "root"))
                .as("root 整层 exempt").isEqualTo(LifecyclePolicy.Decision.DENY);
        assertThat(policy.decideExpunge(
                new MemView("m4", "/c", "funcall", "n", "root", 0.005, Map.of()), "root"))
                .as("root 整层 exempt（全 kind）").isEqualTo(LifecyclePolicy.Decision.DENY);

        LifecycleProperties withKindExempt = new LifecycleProperties(null, null, null, null, null, null,
                null, null, Map.of(
                        "session", layer(),
                        "project", layer("kinds", Map.of("defn",
                                new PolicyParams.KindOverride(null, null, null, true))),
                        "root", layer("exempt", true),
                        "default", layer()));
        DefaultLifecyclePolicy kindPolicy = new DefaultLifecyclePolicy(withKindExempt);
        assertThat(kindPolicy.decideExpunge(
                new MemView("m5", "/c", "defn", "n", "project", 0.005, Map.of()), "project"))
                .as("(layer,kind) 覆盖格恢复结构性永存").isEqualTo(LifecyclePolicy.Decision.DENY);
        assertThat(kindPolicy.decideExpunge(
                new MemView("m6", "/c", "is", "n", "project", 0.005, Map.of()), "project"))
                .isEqualTo(LifecyclePolicy.Decision.ALLOW);
    }

    @Test
    void ambientGuardRejectsFreezingConfig() {
        // 平衡值 = δ×τ÷冷却 = 0.01×180d÷1d = 1.8 ≥ 0.6 → 拒启（报错三键齐列）
        // 注意第 6 参才是 injectReinforceDelta（第 5 为 bodyReinforceDelta）
        LifecycleProperties freezing = new LifecycleProperties(null, null, null, null,
                null, 0.01, 86_400_000L, null,
                Map.of("session", layer(), "project", layer("decay", 180.0), "default", layer()));
        DefaultLifecyclePolicy policy = new DefaultLifecyclePolicy(freezing);
        assertThatThrownBy(() -> policy.validateAmbientGuard(freezing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("project")
                .hasMessageContaining("inject-reinforce-delta")
                .hasMessageContaining("ambient-reinforce-cooldown-ms");
    }

    @Test
    void ambientGuardPassesDefaultsAndSkipsExemptLayers() {
        // 缺省 0.002×180÷1 = 0.36 < 0.6 通过；root exempt 不参与校验（τ 再短也不拦）
        LifecycleProperties ok = new LifecycleProperties(null, null, null, null,
                null, 0.002, 86_400_000L, null,
                Map.of("session", layer(), "project", layer("decay", 180.0),
                        "root", layer("exempt", true), "default", layer()));
        new DefaultLifecyclePolicy(ok).validateAmbientGuard(ok); // 不抛即过
    }
}
