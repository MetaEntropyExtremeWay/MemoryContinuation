package com.meew.worker;

import com.meew.service.verbatim.VerbatimClusterService;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 原文层语义聚团调度壳：fixedDelay 轮询脏会话重算，全部逻辑在
 * {@link VerbatimClusterService}。独立于 TTL 清扫 VerbatimGcWorker（生命周期
 * 硬删与团号维护两类两物，节奏 / 开关互不绑）。
 * 开关 lmg.mem.verbatim.cluster-enabled（缺省开）；测试关掉后直调 sweep()。
 */
@Component
@ConditionalOnProperty(name = "lmg.mem.verbatim.cluster-enabled", havingValue = "true", matchIfMissing = true)
public class VerbatimClusterWorker {

    /** 单轮扫的会话数上限（脏会话多时防单轮长跑；下轮 fixedDelay 续扫）。 */
    static final int SWEEP_LIMIT = 64;

    private final VerbatimClusterService clustering;

    public VerbatimClusterWorker(VerbatimClusterService clustering) {
        this.clustering = clustering;
    }

    @Scheduled(fixedDelayString = "${lmg.mem.verbatim.cluster-interval-ms:30000}",
               initialDelayString = "${lmg.mem.verbatim.cluster-initial-delay-ms:60000}")
    public void tick() {
        clustering.sweep(SWEEP_LIMIT);
    }
}
