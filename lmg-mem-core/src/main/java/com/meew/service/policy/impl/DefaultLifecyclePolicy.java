package com.meew.service.policy.impl;

import com.meew.service.policy.LifecyclePolicy;
import com.meew.service.policy.MemView;
import com.meew.service.policy.PolicyParams;

import com.meew.config.LifecycleProperties;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 缺省内置策略（「用进废退」）：未安装治理插件时生效，单机版零配置可用。
 * 参数全走配置（{@link LifecycleProperties}，层缺省 + (layer,kind) 覆盖矩阵）；
 * 三点位裁决：
 * <ul>
 *   <li>expunge：按生效参数 {@link PolicyParams#exempt()} 裁决——豁免格 DENY
 *       （不衰减不自动 GC；显式死亡通道不受此限），其余 ALLOW（全类型用进废退）。
 *       缺省配置：root 整层 exempt（管理员治理面）、project/session 全参与；
 *       旧 kind 硬编码分流（root 全 DENY / project defn·funcall DENY）已退役，
 *       等价行为改由 yml 覆盖表达；</li>
 *   <li>forget：放行（依赖反查是核心机械规则，不属策略）；</li>
 *   <li>promotion：放行（缺省不拦晋升；收紧场景由治理插件改判 DENY / REVIEW）；</li>
 * </ul>
 */
public class DefaultLifecyclePolicy implements LifecyclePolicy {

    /** 恒注入区成员的 kind（is@非 session 层）——护栏校验按此 kind 取各层 τ。 */
    public static final String AMBIENT_KIND = "is";

    /** 注入档平衡值不得超过的激活线（晋升重置值——超过则恒注入区冻结、新条目进不来）。 */
    public static final double AMBIENT_BALANCE_CEILING = 0.6;

    private final Map<String, PolicyParams> layers;

    public DefaultLifecyclePolicy(LifecycleProperties props) {
        this.layers = props.layers();
    }

    @Override
    public Decision decidePromotion(MemView mem, String fromLayer, String toLayer) {
        return Decision.ALLOW;
    }

    @Override
    public Decision decideExpunge(MemView mem, String layer) {
        return params(layer, mem.kind()).exempt() ? Decision.DENY : Decision.ALLOW;
    }

    @Override
    public Decision decideForget(MemView mem) {
        return Decision.ALLOW;
    }

    @Override
    public PolicyParams params(String layer) {
        PolicyParams p = layers.get(layer);
        if (p == null) {
            p = layers.get("default");
        }
        return p != null ? p : new PolicyParams(null, null, null, null, null, null);
    }

    /** (layer,kind) 生效参数（层缺省 + kinds 覆盖合并，单源 {@link PolicyParams#forKind}）。 */
    public PolicyParams params(String layer, String kind) {
        return params(layer).forKind(kind);
    }

    /**
     * 恒注入区冻结护栏（启动校验，违反即拒启）：注入档强化每冷却周期 +δ，衰减每 τ
     * 拉回，平衡值 ≈ δ_inject × τ ÷ 冷却周期。平衡 ≥ 晋升重置 0.6 时老成员被注入
     * 强化顶到饱和、新晋升条目（0.6 起步）永远挤不进预算——恒注入区冻结（无换血）。
     * 校验覆盖所有可能持恒注入区成员的层（非 session 层，is 非 exempt 者）。
     */
    public void validateAmbientGuard(LifecycleProperties props) {
        Set<String> toCheck = new LinkedHashSet<>(layers.keySet());
        toCheck.add("default");
        toCheck.remove("session");
        for (String layer : toCheck) {
            PolicyParams p = params(layer, AMBIENT_KIND);
            if (p.exempt()) {
                continue; // 豁免层不衰减——注入强化无 GC 风险（排序饱和无害）
            }
            double tauMs = p.decayDays() * 86_400_000.0;
            double balance = props.injectReinforceDelta() * tauMs / props.ambientReinforceCooldownMs();
            if (balance >= AMBIENT_BALANCE_CEILING) {
                throw new IllegalStateException(("恒注入区冻结护栏违反：layer=%s 的注入档平衡值 %.3f ≥ %.2f"
                        + "（晋升重置值，超过则恒注入区冻结无换血）。修法三选一（当前值："
                        + "inject-reinforce-delta=%s, layers.%s.decay-days=%s, ambient-reinforce-cooldown-ms=%s）："
                        + "调小 inject-reinforce-delta / 调大 ambient-reinforce-cooldown-ms /"
                        + " layers.%s.kinds.is 配更长 decay-days 或 exempt")
                        .formatted(layer, balance, AMBIENT_BALANCE_CEILING,
                                props.injectReinforceDelta(), layer, p.decayDays(),
                                props.ambientReinforceCooldownMs(), layer));
            }
        }
    }
}
