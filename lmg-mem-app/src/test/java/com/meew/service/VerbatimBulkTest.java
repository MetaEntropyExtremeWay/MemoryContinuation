package com.meew.service;

import com.meew.repository.MemoryRepository;
import com.meew.repository.OutboxRepository;
import com.meew.repository.VerbatimOutboxRepository;
import com.meew.repository.VerbatimRepository;
import com.meew.service.embed.EmbeddingClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 原文层 bulk 写集成测试：写读往返（行 / seq 续接 / 事件 / 审计 / 词面触发器）
 * ＋异步向量化接线（processBatch 双队列排空）＋失败退避与死信重排（service 面）。
 * 类间共享库：各断言只看自己的行；每个用例收尾排空双队列，不给 IndexingTest
 * 的精确计数断言留 pending。
 */
public class VerbatimBulkTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;
    @Autowired
    IndexingService indexing;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    EmbeddingClient embeddings;

    /** 失败注入：embed 必炸（镜像 IndexingTest 同款），验证退避 / 死信 / 重排环。 */
    static final class FailingEmbeddings implements EmbeddingClient {
        @Override public String model() { return "failing"; }
        @Override public float[] embed(String text) { throw new IllegalStateException("boom"); }
        @Override public List<float[]> embedBatch(List<String> texts) { throw new IllegalStateException("boom"); }
    }

    /** 独立 session context（挂 /root 下，layer=session——写侧形态）。 */
    private String ctx() {
        String id = "/vb-" + UUID.randomUUID();
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?, '/root', 'session', ?, ?)",
                id, id, System.currentTimeMillis());
        return id;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> bulk(String ctx, List<Map<String, Object>> rows) {
        return (Map<String, Object>) rest.postForObject(
                "/verbatim/bulk", Map.of("context_id", ctx, "rows", rows), Map.class);
    }

    private Map<String, Object> row(String role, String text) {
        return Map.of("turn_role", role, "text", text);
    }

    private String embStatus(String vbId) {
        return db.queryForObject("SELECT emb_status FROM memories_verbatim WHERE vb_id = ?", String.class, vbId);
    }

    private Integer vecDims(String vbId) {
        List<Integer> r = db.queryForList(
                "SELECT vector_dims(embedding) FROM verbatim_vec WHERE vb_id = ?", Integer.class, vbId);
        return r.isEmpty() ? null : r.get(0); // 无行 = 未向量化（queryForObject 无行会抛）
    }

    @Test
    @SuppressWarnings("unchecked")
    void bulkWritesRowsWithServerAssignedSeq() {
        String c = ctx();
        long t0 = System.currentTimeMillis();
        Map<String, Object> resp = bulk(c, List.of(
                Map.of("turn_role", "user", "text", "帮我把周报的排版口径统一一下"),
                Map.of("turn_role", "assistant", "text", "好的，先统一字号与列宽口径", "meta", Map.of("engram", "g1")),
                Map.of("turn_role", "user", "text", "回放补写行", "ts", 1234567890L)));
        assertThat(((Number) resp.get("written")).intValue()).isEqualTo(3);
        List<String> ids = (List<String>) resp.get("vb_ids");
        assertThat(ids).hasSize(3);

        // 行核：seq 服务端续接 1..3；ts 缺省取写时钟、显式带值原样落；meta 原样存取
        List<Map<String, Object>> rows = db.queryForList("""
                SELECT seq, ts, turn_role, text, meta->>'engram' AS engram, emb_status
                FROM memories_verbatim WHERE vb_id IN (?, ?, ?) ORDER BY seq
                """, ids.get(0), ids.get(1), ids.get(2));
        assertThat(rows).hasSize(3);
        assertThat(((Number) rows.get(0).get("seq")).intValue()).isEqualTo(1);
        assertThat(((Number) rows.get(1).get("seq")).intValue()).isEqualTo(2);
        assertThat(((Number) rows.get(2).get("seq")).intValue()).isEqualTo(3);
        assertThat((Long) rows.get(0).get("ts")).isGreaterThanOrEqualTo(t0);
        assertThat((Long) rows.get(2).get("ts")).isEqualTo(1234567890L);
        assertThat(rows.get(0).get("turn_role")).isEqualTo("user");
        assertThat(rows.get(1).get("text")).isEqualTo("好的，先统一字号与列宽口径");
        assertThat(rows.get(1).get("engram")).isEqualTo("g1");
        assertThat(rows.get(0).get("engram")).isNull(); // 无 meta 行落 '{}'
        assertThat(rows.get(0).get("emb_status")).isEqualTo("pending");

        // 词面触发器：CJK 单字/bigram 进 terms（同条目面口径）
        assertThat(db.queryForObject(
                "SELECT search_terms @> ARRAY['周报'] FROM memories_verbatim WHERE vb_id = ?",
                Boolean.class, ids.get(0))).isTrue();
        assertThat(db.queryForObject(
                "SELECT left(search_head, 6) FROM memories_verbatim WHERE vb_id = ?",
                String.class, ids.get(0))).isEqualTo("帮我把周报的");

        // 写主表同事务入队：三行各一条 pending 事件
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_outbox WHERE vb_id IN (?, ?, ?) AND status = 'pending'",
                Integer.class, ids.get(0), ids.get(1), ids.get(2))).isEqualTo(3);

        // 审计行（controller 编排位、业务事务外即时提交；hits = 行数）
        assertThat(db.queryForObject(
                "SELECT hits FROM audit_log WHERE event = 'verbatim-write' AND context_id = ? ORDER BY id DESC LIMIT 1",
                Integer.class, c)).isEqualTo(3);

        indexing.processBatch(100); // 收尾排空（消费自己的行，也顺带清他类遗留）
    }

    @Test
    void seqContinuesAcrossCallsAndContextsAreIndependent() {
        String a = ctx();
        String b = ctx();
        bulk(a, List.of(row("user", "第一轮问题")));
        bulk(a, List.of(row("user", "第二轮问题"), row("user", "第三轮问题")));
        bulk(b, List.of(row("user", "另一个会话的第一轮")));
        assertThat(db.queryForObject(
                "SELECT MAX(seq) FROM memories_verbatim WHERE context_id = ?", Integer.class, a)).isEqualTo(3);
        assertThat(db.queryForObject(
                "SELECT MAX(seq) FROM memories_verbatim WHERE context_id = ?", Integer.class, b)).isEqualTo(1);
        indexing.processBatch(100); // 收尾排空
    }

    @Test
    @SuppressWarnings("unchecked")
    void processBatchEmbedsIntoVerbatimVec() {
        indexing.processBatch(100); // 先排空双队列遗留，断言只看自己的行
        String c = ctx();
        Map<String, Object> resp = bulk(c, List.of(row("assistant", "verbatim embed probe text")));
        String id = ((List<String>) resp.get("vb_ids")).get(0);
        assertThat(vecDims(id)).isNull(); // worker 关闭：写入后未向量化
        assertThat(embStatus(id)).isEqualTo("pending");

        int ok = indexing.processBatch(100);
        assertThat(ok).isGreaterThanOrEqualTo(1); // 连同其他测试遗留的 pending 一并消费

        assertThat(vecDims(id)).isEqualTo(2560);
        assertThat(embStatus(id)).isEqualTo("success");
        assertThat(db.queryForObject(
                "SELECT emb_model FROM memories_verbatim WHERE vb_id = ?", String.class, id))
                .isEqualTo("stub-hash-2560");
        assertThat(db.queryForObject(
                "SELECT status FROM verbatim_outbox WHERE vb_id = ?", String.class, id)).isEqualTo("processed");
        assertThat(db.queryForObject(
                "SELECT processed_at IS NOT NULL FROM verbatim_outbox WHERE vb_id = ?",
                Boolean.class, id)).isTrue();
    }

    @Test
    void rejectsUnknownContextAndBadRows() {
        // 未知 context / 空 rows / 超 500 行 / 坏 role / 空白 text：全批 400、无行落库
        assertThat(postStatus("/vb-nope", List.of(row("user", "x")))).isEqualTo(400);

        String c = ctx();
        List<Map<String, Object>> tooMany = IntStream.range(0, 501)
                .mapToObj(i -> row("user", "r" + i)).toList();
        assertThat(postStatus(c, List.of())).isEqualTo(400);
        assertThat(postStatus(c, tooMany)).isEqualTo(400);
        assertThat(postStatus(c, List.of(Map.of("turn_role", "tool", "text", "x")))).isEqualTo(400);
        assertThat(postStatus(c, List.of(Map.of("turn_role", "user", "text", "   ")))).isEqualTo(400);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_verbatim WHERE context_id = ?", Integer.class, c)).isZero();
    }

    @SuppressWarnings("rawtypes")
    private int postStatus(String ctx, List<Map<String, Object>> rows) {
        return rest.postForEntity("/verbatim/bulk",
                Map.of("context_id", ctx, "rows", rows), Map.class).getStatusCode().value();
    }

    @Test
    @SuppressWarnings("unchecked")
    void failureMarksRetryThenDeadThenRequeueRecovers() {
        indexing.processBatch(100); // 排空双队列，失败注入只打自己的探针
        String c = ctx();
        Map<String, Object> resp = bulk(c, List.of(row("user", "verbatim dead letter probe")));
        String id = ((List<String>) resp.get("vb_ids")).get(0);

        // base=0：退避立即可试；max=2：两次失败即死信
        IndexingService failing = new IndexingService(new OutboxRepository(db), new MemoryRepository(db),
                new VerbatimOutboxRepository(db), new VerbatimRepository(db, new ObjectMapper()),
                new FailingEmbeddings(), tx, 0, 2);
        failing.processBatch(100); // 第 1 次：retry=1，仍 pending
        assertThat(embStatus(id)).isEqualTo("failed");
        assertThat(db.queryForObject(
                "SELECT status FROM verbatim_outbox WHERE vb_id = ?", String.class, id)).isEqualTo("pending");

        failing.processBatch(100); // 第 2 次：达上限 → dead
        Map<String, Object> dead = db.queryForMap(
                "SELECT status, retry_count FROM verbatim_outbox WHERE vb_id = ?", id);
        assertThat(dead.get("status")).isEqualTo("dead");
        assertThat(((Number) dead.get("retry_count")).intValue()).isEqualTo(2);

        // 原文死信唯一恢复口：service 面重排（无 HTTP 面），行回到全新 pending
        assertThat(indexing.requeueVerbatimDead(id)).isEqualTo(1);
        assertThat(indexing.requeueVerbatimDead(id)).isZero(); // 幂等：无死信返 0
        assertThat(db.queryForObject(
                "SELECT status FROM verbatim_outbox WHERE vb_id = ?", String.class, id)).isEqualTo("pending");
        assertThat(db.queryForObject(
                "SELECT retry_count FROM verbatim_outbox WHERE vb_id = ?", Integer.class, id)).isZero();

        indexing.processBatch(100); // 恢复消费（stub）→ 补偿成功
        assertThat(embStatus(id)).isEqualTo("success");
        assertThat(vecDims(id)).isEqualTo(2560);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_outbox WHERE status = 'pending'", Integer.class)).isZero();
    }
}
