package com.meew.service.policy;

/**
 * 生命周期治理决策钩子：点位固定、实现可换。核心域只在固定点位
 * 调用钩子，缺省实现为内置用进废退策略（{@link DefaultLifecyclePolicy}）；
 * 注册任意 {@code LifecyclePolicy} bean 即整体顶替（治理插件的外挂点）。
 *
 * 三点位：promotion（晋升前——消费点 LifecycleService.promote，REVIEW 入
 * 人工审核队列 reason='promotion'）、expunge（GC 物理删除前）、forget
 * （遗忘权销毁前）。返回 REVIEW = 转人工审核（review_queue + /reviews
 * 批复，未批准 = 不动作）。
 *
 * 机械不智能：实现是确定性规则 / 配置（阈值、白名单、层级约束），不得做 LLM
 * 判定——治理点须确定性可审计（「服务端无脑可靠」）。
 */
public interface LifecyclePolicy {

    enum Decision { ALLOW, DENY, REVIEW }

    /** 晋升前（agent 侧评估提交、克隆至上层前；调用点见 LifecycleService.promote）。 */
    Decision decidePromotion(MemView mem, String fromLayer, String toLayer);

    /** GC 物理删除前（activation 跌破 gc-threshold 的自动清理候选）。 */
    Decision decideExpunge(MemView mem, String layer);

    /** 遗忘权销毁前（/memories/destroy）。mode=force 只越过依赖反查，不越过本钩子。 */
    Decision decideForget(MemView mem);

    /** 按 layer 的生命周期参数（阈值 / 衰减速率；未知 layer 取 default 条目）。 */
    PolicyParams params(String layer);
}
