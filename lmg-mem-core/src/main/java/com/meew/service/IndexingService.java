package com.meew.service;

import com.meew.repository.MemoryRepository;
import com.meew.repository.OutboxRepository;
import com.meew.repository.VerbatimOutboxRepository;
import com.meew.repository.VerbatimRepository;
import com.meew.service.embed.EmbeddingClient;
import com.meew.service.embed.Vectors;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Outbox 消费核心：pending 事件 → 向量化 → memories_vec / verbatim_vec + emb_status。
 * 双队列（条目面 outbox_event 与原文层 verbatim_outbox）同一套纪律各自排空：
 * 事件粒度事务、指数退避、死信终态、批内有界并行——两类记忆消费互不挤占。
 *
 * 事件粒度事务：每事件一个 TransactionTemplate 事务，单事件失败只回滚自身、
 * 不拖垮批次——PG 出错即中止当前事务，因此失败标记（retry_count+1、退避时间、
 * emb_status=failed）必须另起新事务写。失败按指数退避（backoff-base-ms 左移
 * 已试次数）推迟再试，达 max-retries 置 dead + ERROR 告警；条目面死信的恢复
 * 路径是同名 upsert 产生新 pending 事件（dead 行保留对账），原文层行只增不改、
 * 无该天然恢复口，死信经 {@link #requeueVerbatimDead} 重排。批内多事件经有界
 * 线程池并行消费（worker.concurrency，缺省 1 串行）。测试直调
 * {@link #processBatch(int)} 同步跑（阻塞到全批落地）。
 */
@Service
public class IndexingService {

    private static final Logger log = LoggerFactory.getLogger(IndexingService.class);

    private final OutboxRepository outbox;
    private final MemoryRepository mems;
    private final VerbatimOutboxRepository verbatimOutbox;
    private final VerbatimRepository verbatims;
    private final EmbeddingClient embeddings;
    private final TransactionTemplate tx;
    private final long backoffBaseMs;
    private final int maxRetries;
    private final ExecutorService pool;

    @Autowired
    public IndexingService(OutboxRepository outbox, MemoryRepository mems,
                           VerbatimOutboxRepository verbatimOutbox, VerbatimRepository verbatims,
                           EmbeddingClient embeddings,
                           TransactionTemplate tx,
                           @Value("${lmg.mem.worker.backoff-base-ms:5000}") long backoffBaseMs,
                           @Value("${lmg.mem.worker.max-retries:5}") int maxRetries,
                           @Value("${lmg.mem.worker.concurrency:1}") int concurrency) {
        this.outbox = outbox;
        this.mems = mems;
        this.verbatimOutbox = verbatimOutbox;
        this.verbatims = verbatims;
        this.embeddings = embeddings;
        this.tx = tx;
        this.backoffBaseMs = backoffBaseMs;
        this.maxRetries = maxRetries;
        // 批内并行度（embed 是 IO 密集、串行吞吐瓶颈）；须 < 数据源连接池上限（Hikari
        // 缺省 10——事件事务内含 embed HTTP 调用，并发即占连接）。缺省 1 = 原串行行为。
        // daemon 线程：进程退出不被空转池拖住
        this.pool = Executors.newFixedThreadPool(Math.max(1, concurrency), r -> {
            Thread t = new Thread(r, "outbox-index");
            t.setDaemon(true);
            return t;
        });
    }

    /** 测试直构便捷形态：并发 1（串行）。 */
    IndexingService(OutboxRepository outbox, MemoryRepository mems,
                    VerbatimOutboxRepository verbatimOutbox, VerbatimRepository verbatims,
                    EmbeddingClient embeddings,
                    TransactionTemplate tx, long backoffBaseMs, int maxRetries) {
        this(outbox, mems, verbatimOutbox, verbatims, embeddings, tx, backoffBaseMs, maxRetries, 1);
    }

    @PreDestroy
    void shutdown() {
        pool.shutdown();
    }

    /**
     * 取一批到期 pending 事件处理（退避未到的不取）；返回成功落库的事件数（失败已记退避，不抛）。
     * 双队列各取一批：条目面（memories）先、原文层（verbatim）后；返回值合计。
     * 批内有界并行：事件互不共享事务（事件粒度事务），且 process 重读当前行状态而非
     * 事件载荷——同 mem 双事件并发也收敛（destroy 后 index 重读即跳、幂等清底与次序无关）。
     */
    public int processBatch(int limit) {
        return drainMemories(limit) + drainVerbatim(limit);
    }

    private int drainMemories(int limit) {
        List<Map<String, Object>> events = outbox.dueEvents(System.currentTimeMillis(), limit);
        if (events.isEmpty()) {
            return 0; // 常态空转不打汇总（worker 秒级轮询，逐批 INFO 会刷屏）
        }
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>(events.size());
        for (Map<String, Object> ev : events) {
            long eventId = ((Number) ev.get("event_id")).longValue();
            String memId = (String) ev.get("mem_id");
            String type = (String) ev.get("event_type");
            tasks.add(() -> {
                try {
                    tx.executeWithoutResult(s -> process(eventId, memId, type));
                    ok.incrementAndGet();
                } catch (RuntimeException e) {
                    log.warn("index event {} ({} {}) failed, will retry: {}", eventId, type, memId, e.getMessage());
                    tx.executeWithoutResult(s -> markFailed(eventId, memId));
                    failed.incrementAndGet();
                }
                return null;
            });
        }
        try {
            pool.invokeAll(tasks); // 阻塞到全批落地（并发 1 时与原串行循环同语义）
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 停机打断：已完成者保留，余下下轮照取
        }
        log.info("outbox batch due={} ok={} failed={}", events.size(), ok.get(), failed.get());
        return ok.get();
    }

    /** 原文层队列排空：同 drainMemories 纪律（事件粒度事务 + 批内并行 + 退避死信）。 */
    private int drainVerbatim(int limit) {
        List<Map<String, Object>> events = verbatimOutbox.dueEvents(System.currentTimeMillis(), limit);
        if (events.isEmpty()) {
            return 0;
        }
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>(events.size());
        for (Map<String, Object> ev : events) {
            long eventId = ((Number) ev.get("event_id")).longValue();
            String vbId = (String) ev.get("vb_id");
            tasks.add(() -> {
                try {
                    tx.executeWithoutResult(s -> processVerbatim(eventId, vbId));
                    ok.incrementAndGet();
                } catch (RuntimeException e) {
                    log.warn("verbatim index event {} ({}) failed, will retry: {}", eventId, vbId, e.getMessage());
                    tx.executeWithoutResult(s -> markVerbatimFailed(eventId, vbId));
                    failed.incrementAndGet();
                }
                return null;
            });
        }
        try {
            pool.invokeAll(tasks);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 停机打断：已完成者保留，余下下轮照取
        }
        log.info("verbatim outbox batch due={} ok={} failed={}", events.size(), ok.get(), failed.get());
        return ok.get();
    }

    private void processVerbatim(long eventId, String vbId) {
        // event_type 现只有 index（原文行只增不改）。重读行现状而非事件载荷：
        // 行已被 GC 删除则跳过（防僵尸复活），仍标 processed。
        List<Map<String, Object>> rows = verbatims.textById(vbId);
        if (!rows.isEmpty()) {
            float[] vec = embeddings.embed((String) rows.get(0).get("text"));
            verbatimOutbox.upsertVector(vbId, Vectors.literal(vec));
            verbatims.markEmbSuccess(vbId, embeddings.model());
        }
        verbatimOutbox.markProcessed(eventId, System.currentTimeMillis());
    }

    private void process(long eventId, String memId, String type) {
        if ("index".equals(type)) {
            handleIndex(memId); // destroyed/缺行 → 跳过（防僵尸复活），仍标 processed
        } else if ("delete".equals(type)) {
            outbox.deleteVector(memId); // 幂等清底（destroy 已同步删）
        } else {
            log.warn("unknown outbox event_type '{}' for {}, marking processed", type, memId);
        }
        outbox.markProcessed(eventId, System.currentTimeMillis());
    }

    private void handleIndex(String memId) {
        List<Map<String, Object>> rows = mems.docAndStatus(memId);
        if (rows.isEmpty() || "destroyed".equals(rows.get(0).get("status"))) {
            return;
        }
        float[] vec = embeddings.embed((String) rows.get(0).get("doc"));
        outbox.upsertVector(memId, Vectors.literal(vec));
        mems.markEmbSuccess(memId, embeddings.model());
    }

    /**
     * 死信重排（service 面，无 HTTP 端点——条目面死信的兜底恢复口）：dead → pending、
     * retry_count 归零、立即可试（next_retry_at / processed_at 清空——行回到全新 pending
     * 态）。幂等：无 dead 行返 0。memId null = 全量。返回重排队行数。
     */
    public int requeueDead(String memId) {
        return outbox.requeueDead(memId);
    }

    /** 原文层死信重排（service 面，无 HTTP 端点——管理操作不进公开 API 的既定口径）；
     *  原文行只增不改、无同名 upsert 天然恢复口，这是原文死信的唯一恢复路径。 */
    public int requeueVerbatimDead(String vbId) {
        return verbatimOutbox.requeueDead(vbId);
    }

    /**
     * 失败标记（独立事务）：retry_count+1 → 未达 max-retries 设指数退避到期时间
     * （base 左移已试次数-1：base/base×2/base×4…）；达上限置 dead + ERROR 告警。
     * mem 的 emb_status 置 failed（dead 后保持，换模型对账走全量重建）。
     */
    private void markFailed(long eventId, String memId) {
        Integer retries = outbox.bumpRetry(eventId);
        if (retries != null && retries >= maxRetries) {
            outbox.markDead(eventId, System.currentTimeMillis());
            log.error("outbox event {} (mem {}) dead after {} retries; a later upsert of the same "
                    + "memory re-enqueues a fresh event, or reset the row manually",
                    eventId, memId, retries);
        } else {
            outbox.scheduleRetry(eventId, retryAt(retries, System.currentTimeMillis()));
        }
        mems.markEmbFailed(memId);
    }

    /** 原文层失败标记（独立事务）：同 markFailed 纪律，作用于 verbatim_outbox / memories_verbatim。 */
    private void markVerbatimFailed(long eventId, String vbId) {
        Integer retries = verbatimOutbox.bumpRetry(eventId);
        if (retries != null && retries >= maxRetries) {
            verbatimOutbox.markDead(eventId, System.currentTimeMillis());
            log.error("verbatim outbox event {} (vb {}) dead after {} retries; requeue via "
                    + "requeueVerbatimDead (verbatim rows have no upsert re-enqueue path)",
                    eventId, vbId, retries);
        } else {
            verbatimOutbox.scheduleRetry(eventId, retryAt(retries, System.currentTimeMillis()));
        }
        verbatims.markEmbFailed(vbId);
    }

    /** 退避到期时间（base 左移已试次数-1；防极端配置移位溢出）。 */
    private long retryAt(Integer retries, long now) {
        long shift = Math.min(retries == null ? 0 : retries - 1, 20);
        return now + (backoffBaseMs << shift);
    }
}
