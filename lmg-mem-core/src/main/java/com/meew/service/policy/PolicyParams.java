package com.meew.service.policy;

import java.util.Map;

/**
 * 按 layer 的生命周期参数（消费点 LifecyclePolicy.params(layer)；「生命周期参数
 * 按 layer 可配置，调整策略不动核心代码」）。层缺省一套，(layer,kind) 覆盖例外
 * （{@link #kinds}——通用规则 + 特定覆盖矩阵，如 project.defn 恢复豁免、
 * session.is 特定 τ）。字段缺省（配置缺项绑定为 null）由紧凑构造器兜底。
 *
 * @param promotionThreshold 晋升候选线（activation 高于此值可提交晋升；消费点 /lifecycle/promotion-scan。
 *                           kind 覆盖不含此键——扫描是层层面板，按 kind 分线无消费点）
 * @param decayDays          activation 衰减时间常数（天数）：不用 ×exp(-Δt/τ)。
 *                           时间常数语义：不用 τ 天后剩 e^-1 ≈ 37%（缺省 30 天不用 ≈ 剩 37%，
 *                           60 天 ≈ 14%）。换算「X 天后剩 Y%」口径：τ = X / -ln(Y)。
 * @param gcThreshold        activation 低于此值的 active 行成为 GC 候选
 * @param maxFailedCount     defn/funcall 连续失败达此次数标记 deprecated
 * @param exempt             本格（层或 layer×kind）豁免衰减遗忘：不衰减、不自动 GC
 *                           （「root 层 = 管理员治理面」整层 true；恢复某格结构性永存
 *                           用 kinds 覆盖）。显式死亡通道（遗忘权 destroy / 人工清理 /
 *                           flow 的 candidate TTL / 任务 deadline）不受此限
 * @param kinds              按 kind 覆盖（键 = is/defn/funcall；null 字段不覆盖，
 *                           非空字段胜出层缺省——见 {@link #forKind}）
 */
public record PolicyParams(Double promotionThreshold, Double decayDays, Double gcThreshold,
                           Integer maxFailedCount, Boolean exempt, Map<String, KindOverride> kinds) {

    public PolicyParams {
        if (promotionThreshold == null) promotionThreshold = 0.8;
        if (decayDays == null || decayDays <= 0) decayDays = 30.0;
        if (gcThreshold == null || gcThreshold < 0) gcThreshold = 0.01;
        if (maxFailedCount == null || maxFailedCount < 1) maxFailedCount = 3;
        if (exempt == null) exempt = false;
        if (kinds == null) kinds = Map.of();
    }

    /** (layer,kind) 覆盖格：字段全可空（null = 不覆盖、沿用层缺省）——不落缺省值，
     *  否则「显式配置值」与「构造器兜底值」不可分辨，合并会拿兜底值顶掉层缺省。 */
    public record KindOverride(Double decayDays, Double gcThreshold, Integer maxFailedCount, Boolean exempt) {}

    /** 解析 (layer,kind) 生效参数：kinds 里该 kind 的非空字段覆盖层缺省，
     *  无覆盖格 = 层缺省原样。衰减 / GC / 失败计数消费点统一走此单源。 */
    public PolicyParams forKind(String kind) {
        KindOverride o = kinds.get(kind);
        if (o == null) {
            return this;
        }
        return new PolicyParams(
                promotionThreshold,
                o.decayDays() != null ? o.decayDays() : decayDays,
                o.gcThreshold() != null ? o.gcThreshold() : gcThreshold,
                o.maxFailedCount() != null ? o.maxFailedCount() : maxFailedCount,
                o.exempt() != null ? o.exempt() : exempt,
                null);
    }
}
