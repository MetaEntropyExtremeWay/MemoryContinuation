package com.meew.worker;

import com.meew.service.IndexingService;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 异步索引调度壳：fixedDelay 轮询 outbox，全部逻辑在 {@link IndexingService}。
 * 开关 lmg.mem.worker.enabled（缺省开）——测试关掉后直调消费核心，免调度竞态。
 */
@Component
@ConditionalOnProperty(name = "lmg.mem.worker.enabled", havingValue = "true", matchIfMissing = true)
public class IndexWorker {

    private final IndexingService indexing;
    private final int batch;

    public IndexWorker(IndexingService indexing, @Value("${lmg.mem.worker.batch:32}") int batch) {
        this.indexing = indexing;
        this.batch = batch;
    }

    @Scheduled(fixedDelayString = "${lmg.mem.worker.interval-ms:1000}",
               initialDelayString = "${lmg.mem.worker.initial-delay-ms:1500}")
    public void tick() {
        indexing.processBatch(batch); // 批汇总观测行由 IndexingService 打（空批静默）
    }
}
