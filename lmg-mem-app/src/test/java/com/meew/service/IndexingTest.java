package com.meew.service;

import com.meew.repository.MemoryRepository;
import com.meew.repository.OutboxRepository;
import com.meew.repository.VerbatimOutboxRepository;
import com.meew.repository.VerbatimRepository;
import com.meew.service.embed.EmbeddingClient;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 异步索引集成测试：测试上下文 worker 关闭（AbstractPgTest），直调
 * {@link IndexingService#processBatch(int)} 同步消费，确定性断言。
 * 类间共享库：processBatch 会连带消费其他测试留下的 pending 事件——各断言只看自己的行。
 */
public class IndexingTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;
    @Autowired
    IndexingService indexing;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    EmbeddingClient embeddings;

    /** 失败注入：embed 必炸，验证失败语义与恢复补偿。 */
    static final class FailingEmbeddings implements EmbeddingClient {
        @Override public String model() { return "failing"; }
        @Override public float[] embed(String text) { throw new IllegalStateException("boom"); }
        @Override public List<float[]> embedBatch(List<String> texts) { throw new IllegalStateException("boom"); }
    }

    @SuppressWarnings("unchecked")
    private String rec(String name, String doc) {
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", name, "doc", doc), Map.class);
        return (String) resp.get("mem_id");
    }

    private Integer dims(String memId) {
        List<Integer> r = db.queryForList(
                "SELECT vector_dims(embedding) FROM memories_vec WHERE mem_id = ?", Integer.class, memId);
        return r.isEmpty() ? null : r.get(0); // 无行 = 未向量化（queryForObject 无行会抛）
    }

    private String embStatus(String memId) {
        return db.queryForObject("SELECT emb_status FROM memories WHERE mem_id = ?", String.class, memId);
    }

    @Test
    void indexesPendingEventsEndToEnd() {
        String a = rec("x-alpha", "alpha doc text");
        String b = rec("x-beta", "beta doc text");
        assertThat(dims(a)).isNull(); // worker 关闭：写入后未向量化
        assertThat(embStatus(a)).isEqualTo("pending");

        int ok = indexing.processBatch(100);
        assertThat(ok).isGreaterThanOrEqualTo(2); // 连同其他测试遗留的 pending 一并消费

        assertThat(dims(a)).isEqualTo(2560);
        assertThat(dims(b)).isEqualTo(2560);
        assertThat(embStatus(a)).isEqualTo("success");
        assertThat(db.queryForObject("SELECT emb_model FROM memories WHERE mem_id = ?", String.class, a))
                .isEqualTo("stub-hash-2560");
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE status = 'pending'", Integer.class))
                .isZero(); // 全部排空
        Long processedAt = db.queryForObject(
                "SELECT processed_at FROM outbox_event WHERE mem_id = ? AND event_type = 'index' ORDER BY event_id DESC LIMIT 1",
                Long.class, a);
        assertThat(processedAt).isNotNull();
    }

    @Test
    void batchLimitRespected() {
        int before = countPending();
        String c = rec("x-lim3", "limit three");
        String d = rec("x-lim4", "limit four");
        assertThat(countPending()).isEqualTo(before + 2);
        indexing.processBatch(1); // 每批一条：pending 恰减一
        assertThat(countPending()).isEqualTo(before + 1);
        indexing.processBatch(100); // 排空（含外部遗留）
        assertThat(embStatus(c)).isEqualTo("success");
        assertThat(embStatus(d)).isEqualTo("success");
    }

    private int countPending() {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE status = 'pending'", Integer.class);
        return n == null ? 0 : n;
    }

    @Test
    void parallelBatchIndexesAllEvents() { // 批内并行度 >1：全事件照样落库、返回计数正确
        indexing.processBatch(100); // 排空遗留，并行批次只吃自己的探针
        String a = rec("x-par1", "parallel probe one");
        String b = rec("x-par2", "parallel probe two");
        String c = rec("x-par3", "parallel probe three");
        String d = rec("x-par4", "parallel probe four");
        IndexingService parallel = new IndexingService(new OutboxRepository(db), new MemoryRepository(db),
                new VerbatimOutboxRepository(db), new VerbatimRepository(db, new com.fasterxml.jackson.databind.ObjectMapper()), embeddings, tx, 5000, 5, 4);
        assertThat(parallel.processBatch(4)).isEqualTo(4);
        assertThat(embStatus(a)).isEqualTo("success");
        assertThat(embStatus(b)).isEqualTo("success");
        assertThat(embStatus(c)).isEqualTo("success");
        assertThat(embStatus(d)).isEqualTo("success");
        assertThat(dims(a)).isEqualTo(2560);
        assertThat(dims(d)).isEqualTo(2560);
    }

    @Test
    void upsertUpdatesVectorInPlace() {
        String id = rec("x-gamma", "gamma version one");
        indexing.processBatch(100);
        assertThat(dims(id)).isEqualTo(2560);
        String before = db.queryForObject(
                "SELECT embedding::text FROM memories_vec WHERE mem_id = ?", String.class, id);

        // 覆盖 doc → 重新排队 → 再消费
        rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "x-gamma",
                "doc", "gamma version two text", "meta", Map.of("version", 1)), Map.class);
        indexing.processBatch(100);

        assertThat(dims(id)).isEqualTo(2560); // 同 mem_id 单行（ON CONFLICT 更新）
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_vec WHERE mem_id = ?", Integer.class, id)).isEqualTo(1);
        String after = db.queryForObject(
                "SELECT embedding::text FROM memories_vec WHERE mem_id = ?", String.class, id);
        assertThat(after).isNotEqualTo(before); // 向量随 doc 变化
    }

    @Test
    void destroyedRowSkipsIndexEvent() { // 写事件后行被 destroy 的竞态：防僵尸复活
        String id = rec("x-delta", "delta will be destroyed");
        rest.postForEntity("/memories/destroy", Map.of("mem_id", id), Map.class); // index 事件仍 pending
        indexing.processBatch(100);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_vec WHERE mem_id = ?", Integer.class, id)).isZero();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND status = 'processed'",
                Integer.class, id)).isGreaterThanOrEqualTo(1); // 事件标 processed，不重试
    }

    @Test
    void deleteEventCleansUp() {
        String id = rec("x-eps", "epsilon");
        indexing.processBatch(100);
        assertThat(dims(id)).isEqualTo(2560);
        rest.postForEntity("/memories/destroy", Map.of("mem_id", id), Map.class); // destroy 已同步删向量 + delete 事件
        indexing.processBatch(100); // delete 事件幂等清底，不报错
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_vec WHERE mem_id = ?", Integer.class, id)).isZero();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'delete' AND status = 'processed'",
                Integer.class, id)).isEqualTo(1);
    }

    @Test
    void failureMarksRetryThenRecovers() { // embedding 故障不阻塞主流程，恢复后补偿
        String id = rec("x-fail", "will fail then recover");
        // base=0：退避立即可试（保留即时补偿语义）；max 拉高防误入死信
        IndexingService failing = new IndexingService(new OutboxRepository(db), new MemoryRepository(db), new VerbatimOutboxRepository(db), new VerbatimRepository(db, new com.fasterxml.jackson.databind.ObjectMapper()), new FailingEmbeddings(), tx, 0, 100);
        int ok = failing.processBatch(100);
        assertThat(ok).isZero();
        assertThat(embStatus(id)).isEqualTo("failed");
        Integer retry = db.queryForObject(
                "SELECT retry_count FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Integer.class, id);
        assertThat(retry).isGreaterThanOrEqualTo(1);
        assertThat(db.queryForObject(
                "SELECT status FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                String.class, id)).isEqualTo("pending"); // 仍待重试

        indexing.processBatch(100); // 恢复（换回 stub）→ 补偿成功
        assertThat(embStatus(id)).isEqualTo("success");
        assertThat(dims(id)).isEqualTo(2560);
    }

    @Test
    void backoffDefersRetryUntilDue() { // 指数退避：到期前不重试（无 sleep 的确定性验证）
        indexing.processBatch(100); // 先排空他测试遗留，失败注入只打自己的探针
        String id = rec("x-backoff", "backoff deferral probe");
        IndexingService failing = new IndexingService(new OutboxRepository(db), new MemoryRepository(db), new VerbatimOutboxRepository(db), new VerbatimRepository(db, new com.fasterxml.jackson.databind.ObjectMapper()), new FailingEmbeddings(), tx, 60_000, 5);
        assertThat(failing.processBatch(100)).isZero();

        Long due = db.queryForObject(
                "SELECT next_retry_at FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Long.class, id);
        assertThat(due).isNotNull();
        assertThat(due).isGreaterThan(System.currentTimeMillis()); // 已排到 60s 后

        assertThat(failing.processBatch(100)).isZero(); // 未到期：不取不试
        assertThat(db.queryForObject(
                "SELECT retry_count FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Integer.class, id)).isEqualTo(1); // 仍只失败过一次

        // 清场：到期归零 + 恢复消费，探针事件不留 pending 妨碍他测试的排空断言
        db.update("UPDATE outbox_event SET next_retry_at = 0 WHERE mem_id = ?", id);
        indexing.processBatch(100);
        assertThat(embStatus(id)).isEqualTo("success");
    }

    @Test
    void deadLetterAfterMaxRetries() { // 达 max-retries 置 dead：不再重试、留痕对账
        indexing.processBatch(100); // 排空遗留，失败只打自己的探针
        String id = rec("x-dead", "dead letter probe");
        IndexingService failing = new IndexingService(new OutboxRepository(db), new MemoryRepository(db), new VerbatimOutboxRepository(db), new VerbatimRepository(db, new com.fasterxml.jackson.databind.ObjectMapper()), new FailingEmbeddings(), tx, 0, 2);

        failing.processBatch(100); // 第 1 次：retry=1，仍 pending
        assertThat(db.queryForObject(
                "SELECT status FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                String.class, id)).isEqualTo("pending");

        failing.processBatch(100); // 第 2 次：达上限 → dead
        Map<String, Object> row = db.queryForMap(
                "SELECT status, retry_count, processed_at FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                id);
        assertThat((String) row.get("status")).isEqualTo("dead");
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(2);
        assertThat(row.get("processed_at")).isNotNull(); // 离开 pending 态的时间戳

        failing.processBatch(100); // dead 不再被取：retry_count 不动
        assertThat(db.queryForObject(
                "SELECT retry_count FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Integer.class, id)).isEqualTo(2);
        assertThat(embStatus(id)).isEqualTo("failed"); // 死信后 emb_status 保持 failed（对账走全量重建）
    }

    private String outboxStatus(String id) {
        return db.queryForObject(
                "SELECT status FROM outbox_event WHERE mem_id = ? AND event_type = 'index'", String.class, id);
    }

    @Test
    void requeueDeadLetterViaService() { // 死信重排（service 面）：dead → pending 归零 → 恢复消费
        indexing.processBatch(100); // 排空遗留，失败只打自己的探针
        String id = rec("x-requeue", "requeue probe");
        IndexingService failing = new IndexingService(new OutboxRepository(db), new MemoryRepository(db), new VerbatimOutboxRepository(db), new VerbatimRepository(db, new com.fasterxml.jackson.databind.ObjectMapper()), new FailingEmbeddings(), tx, 0, 2);
        failing.processBatch(100);
        failing.processBatch(100); // 两次 → dead
        assertThat(outboxStatus(id)).isEqualTo("dead");

        assertThat(indexing.requeueDead(id)).isEqualTo(1);
        assertThat(outboxStatus(id)).isEqualTo("pending");
        assertThat(db.queryForObject(
                "SELECT retry_count FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Integer.class, id)).isZero(); // 退避计数归零、立即可试
        assertThat(embStatus(id)).isEqualTo("failed"); // 尚未消费

        assertThat(indexing.requeueDead(id)).isZero(); // 幂等：该 mem 已无死信，点名重排返 0

        indexing.processBatch(100); // 恢复消费（stub）→ 向量补齐
        assertThat(embStatus(id)).isEqualTo("success");
        assertThat(dims(id)).isEqualTo(2560);
    }

    @Test
    void requeueAllDeadLetters() { // 全量重排（memId null）：自有死信必含其中，行回到全新 pending
        indexing.processBatch(100); // 排空遗留
        String id = rec("x-requeue-all", "requeue all probe");
        IndexingService failing = new IndexingService(new OutboxRepository(db), new MemoryRepository(db), new VerbatimOutboxRepository(db), new VerbatimRepository(db, new com.fasterxml.jackson.databind.ObjectMapper()), new FailingEmbeddings(), tx, 0, 2);
        failing.processBatch(100);
        failing.processBatch(100);
        assertThat(outboxStatus(id)).isEqualTo("dead");

        assertThat(indexing.requeueDead(null)).isGreaterThanOrEqualTo(1); // 共享库：含其他类遗留死信
        assertThat(outboxStatus(id)).isEqualTo("pending");
        assertThat(db.queryForObject(
                "SELECT retry_count FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Integer.class, id)).isZero();

        indexing.processBatch(100); // 顺带排空复活的事件（含他类遗留），自己的探针恢复
        assertThat(embStatus(id)).isEqualTo("success");
    }
}
