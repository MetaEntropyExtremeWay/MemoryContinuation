package com.meew.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * outbox_event 与向量面（memories_vec）数据访问。enqueue / deleteVector 同时
 * 服务写路径（recording / destroy 同事务调用）与生命周期 GC 的销毁三步；
 * 消费侧（dueEvents / 失败标记族）归 IndexingService。
 */
@Repository
public class OutboxRepository {

    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 入队 pending 事件（与调用方业务写同事务——落库与事件原子）。 */
    public void enqueue(String memId, String eventType, long now) {
        jdbc.update("""
                INSERT INTO outbox_event (mem_id, event_type, status, retry_count, created_at)
                VALUES (?, ?, 'pending', 0, ?)
                """, memId, eventType, now);
    }

    /** 向量行删除（destroy 同步删 + 消费侧幂等清底；状态翻转不触发 FK 级联，显式删）。 */
    public void deleteVector(String memId) {
        jdbc.update("DELETE FROM memories_vec WHERE mem_id = ?", memId);
    }

    /** 取一批到期 pending 事件（退避未到的不取），event_id 升序。 */
    public List<Map<String, Object>> dueEvents(long now, int limit) {
        return jdbc.queryForList("""
                SELECT event_id, mem_id, event_type FROM outbox_event
                WHERE status = 'pending' AND COALESCE(next_retry_at, 0) <= ?
                ORDER BY event_id LIMIT ?
                """, now, limit);
    }

    /** 事件处理完成标记。 */
    public void markProcessed(long eventId, long now) {
        jdbc.update("UPDATE outbox_event SET status = 'processed', processed_at = ? WHERE event_id = ?", now, eventId);
    }

    /** 向量落库（upsert——重放 / 重建索引幂等）；vecLiteral 由调用方算好。 */
    public void upsertVector(String memId, String vecLiteral) {
        jdbc.update("""
                INSERT INTO memories_vec (mem_id, embedding) VALUES (?, ?::vector)
                ON CONFLICT (mem_id) DO UPDATE SET embedding = EXCLUDED.embedding
                """, memId, vecLiteral);
    }

    /** retry_count 自增并回读（失败标记的退避计算基准）。 */
    public Integer bumpRetry(long eventId) {
        return jdbc.queryForObject(
                "UPDATE outbox_event SET retry_count = retry_count + 1 WHERE event_id = ? RETURNING retry_count",
                Integer.class, eventId);
    }

    /** 达上限置 dead（processed_at 记终结时刻；「曾是死信」的事实由审计行留痕）。 */
    public void markDead(long eventId, long now) {
        jdbc.update("UPDATE outbox_event SET status = 'dead', processed_at = ? WHERE event_id = ?", now, eventId);
    }

    /** 指数退避到期时间（base 左移已试次数-1：base/base×2/base×4…）。 */
    public void scheduleRetry(long eventId, long at) {
        jdbc.update("UPDATE outbox_event SET next_retry_at = ? WHERE event_id = ?", at, eventId);
    }

    /** 死信重排：dead → pending、retry_count 归零、立即可试；memId null = 全量。返回重排队行数。 */
    public int requeueDead(String memId) {
        if (memId == null) {
            return jdbc.update(
                    "UPDATE outbox_event SET status = 'pending', retry_count = 0, next_retry_at = NULL, processed_at = NULL "
                            + "WHERE status = 'dead'");
        }
        return jdbc.update(
                "UPDATE outbox_event SET status = 'pending', retry_count = 0, next_retry_at = NULL, processed_at = NULL "
                        + "WHERE status = 'dead' AND mem_id = ?", memId);
    }
}
