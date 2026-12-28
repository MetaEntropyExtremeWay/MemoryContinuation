package com.meew.worker;

import com.meew.service.VerbatimService;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 原文层 TTL 清扫调度壳：fixedDelay 轮询 sweepExpired，全部逻辑在
 * {@link VerbatimService}。独立于条目面 DecayWorker（两类两物——原文层
 * 生命周期自管，不进 activation sweep，节奏 / 开关互不绑）。
 * 开关 lmg.mem.verbatim.gc-enabled（缺省开）；测试关掉后直调 sweepExpired()。
 */
@Component
@ConditionalOnProperty(name = "lmg.mem.verbatim.gc-enabled", havingValue = "true", matchIfMissing = true)
public class VerbatimGcWorker {

    private final VerbatimService verbatim;

    public VerbatimGcWorker(VerbatimService verbatim) {
        this.verbatim = verbatim;
    }

    @Scheduled(fixedDelayString = "${lmg.mem.verbatim.gc-interval-ms:3600000}",
               initialDelayString = "${lmg.mem.verbatim.gc-initial-delay-ms:60000}")
    public void tick() {
        verbatim.sweepExpired(); // 周期汇总观测行由 sweepExpired 打
    }
}
