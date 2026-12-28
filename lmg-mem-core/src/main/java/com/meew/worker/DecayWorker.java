package com.meew.worker;

import com.meew.service.LifecycleService;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 生命周期调度壳：fixedDelay 轮询 sweep（衰减 + 阈值 GC），全部逻辑在
 * {@link LifecycleService}。开关 lmg.mem.lifecycle.enabled（缺省开）——
 * 测试关掉后直调 sweep()，免调度竞态（同 worker 先例）。
 */
@Component
@ConditionalOnProperty(name = "lmg.mem.lifecycle.enabled", havingValue = "true", matchIfMissing = true)
public class DecayWorker {

    private final LifecycleService lifecycle;

    public DecayWorker(LifecycleService lifecycle) {
        this.lifecycle = lifecycle;
    }

    @Scheduled(fixedDelayString = "${lmg.mem.lifecycle.interval-ms:3600000}",
               initialDelayString = "${lmg.mem.lifecycle.initial-delay-ms:60000}")
    public void tick() {
        lifecycle.sweep(); // 周期汇总观测行由 LifecycleService.sweep 打
    }
}
