package com.meew.config;

import com.meew.service.policy.PolicyParams;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 生命周期域配置（前缀 lmg.mem.lifecycle）。按 layer 参数直接绑定为
 * {@link PolicyParams}（缺项由其紧凑构造器兜底；逐字段语义见其 javadoc）。
 *
 * @param enabled         衰减 / GC 调度开关（关 = 配置即断路器，强化 / 失败上报不受影响）
 * @param intervalMs      sweep 轮询间隔
 * @param initialDelayMs  首轮延迟（避开启动高峰）
 * @param reinforceDelta      查询命中档强化步长（search 命中 +δ 封顶 1.0）
 * @param bodyReinforceDelta  body 取用档强化步长（/memories/get body 面 +δ——取 value
 *                            即执行，信号强于查询命中）
 * @param injectReinforceDelta 注入档强化步长（load-context 恒注入区成员限定 +δ——被注入
 *                            非被使用，弱档；平衡值 ≈ δ×τ÷冷却 必须低于晋升重置 0.6，
 *                            否则恒注入区冻结——护栏校验见 LifecycleConfig）
 * @param ambientReinforceCooldownMs 注入档冷却：同一行两次注入强化最小间隔（缺省 24h、
 *                            下限 1h——三消费口〔exo 会话级 / daemon prefill 每回合 / 服务端
 *                            GET〕被同一冷却覆盖，注入频率不可绕开护栏分母）
 * @param flowCandidateTtlMs flow candidate 自动销毁 TTL（last_verified_at 超过即入 GC 候选；
 *                        stable / deprecated 不自动销毁）。暂定 30 天，正式定值随运营步呈报
 * @param layers          按 layer 参数表；未知 layer 取 default 条目
 */
@ConfigurationProperties(prefix = "lmg.mem.lifecycle")
public record LifecycleProperties(
        Boolean enabled, Long intervalMs, Long initialDelayMs,
        Double reinforceDelta, Double bodyReinforceDelta, Double injectReinforceDelta,
        Long ambientReinforceCooldownMs, Long flowCandidateTtlMs, Map<String, PolicyParams> layers) {

    /** 注入档冷却下限：分钟级冷却没有对应场景（挡的是 prefill 每回合注入的高频强化）。 */
    public static final long COOLDOWN_FLOOR_MS = 3_600_000L;

    public LifecycleProperties {
        if (enabled == null) enabled = true;
        if (intervalMs == null || intervalMs <= 0) intervalMs = 3_600_000L;
        if (initialDelayMs == null || initialDelayMs < 0) initialDelayMs = 60_000L;
        if (reinforceDelta == null || reinforceDelta < 0) reinforceDelta = 0.05;
        if (bodyReinforceDelta == null || bodyReinforceDelta < 0) bodyReinforceDelta = 0.10;
        if (injectReinforceDelta == null || injectReinforceDelta < 0) injectReinforceDelta = 0.002;
        if (ambientReinforceCooldownMs == null || ambientReinforceCooldownMs <= 0) {
            ambientReinforceCooldownMs = 86_400_000L;
        }
        if (ambientReinforceCooldownMs < COOLDOWN_FLOOR_MS) {
            throw new IllegalArgumentException("lmg.mem.lifecycle.ambient-reinforce-cooldown-ms must be >= "
                    + COOLDOWN_FLOOR_MS + " (1h); got " + ambientReinforceCooldownMs);
        }
        if (flowCandidateTtlMs == null || flowCandidateTtlMs <= 0) flowCandidateTtlMs = 2_592_000_000L;
        if (layers == null) layers = Map.of();
    }
}
