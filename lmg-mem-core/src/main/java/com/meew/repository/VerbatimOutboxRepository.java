package com.meew.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * verbatim_outbox 与向量面（verbatim_vec）数据访问——形态镜像 {@link OutboxRepository}
 * （条目面队列），独立成队：原文层与条目层的消费节奏、积压治理互不挤占。
 * enqueue 服务 bulk 写路径（同事务落库与事件原子）；消费侧归 IndexingService。
 */
@Repository
public class VerbatimOutboxRepository {

    private final JdbcTemplate jdbc;

    public VerbatimOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 入队 pending 事件（与调用方业务写同事务——落库与事件原子）。 */
    public void enqueue(String vbId, String eventType, long now) {
        jdbc.update("""
                INSERT INTO verbatim_outbox (vb_id, event_type, status, retry_count, created_at)
                VALUES (?, ?, 'pending', 0, ?)
                """, vbId, eventType, now);
    }

    /** 取一批到期 pending 事件（退避未到的不取），event_id 升序。 */
    public List<Map<String, Object>> dueEvents(long now, int limit) {
        return jdbc.queryForList("""
                SELECT event_id, vb_id, event_type FROM verbatim_outbox
                WHERE status = 'pending' AND COALESCE(next_retry_at, 0) <= ?
                ORDER BY event_id LIMIT ?
                """, now, limit);
    }

    /** 事件处理完成标记。 */
    public void markProcessed(long eventId, long now) {
        jdbc.update("UPDATE verbatim_outbox SET status = 'processed', processed_at = ? WHERE event_id = ?", now, eventId);
    }

    /** 向量落库（upsert——重放 / 重建索引幂等）；vecLiteral 由调用方算好。 */
    public void upsertVector(String vbId, String vecLiteral) {
        jdbc.update("""
                INSERT INTO verbatim_vec (vb_id, embedding) VALUES (?, ?::vector)
                ON CONFLICT (vb_id) DO UPDATE SET embedding = EXCLUDED.embedding
                """, vbId, vecLiteral);
    }

    /** retry_count 自增并回读（失败标记的退避计算基准）。 */
    public Integer bumpRetry(long eventId) {
        return jdbc.queryForObject(
                "UPDATE verbatim_outbox SET retry_count = retry_count + 1 WHERE event_id = ? RETURNING retry_count",
                Integer.class, eventId);
    }

    /** 达上限置 dead（processed_at 记终结时刻）。 */
    public void markDead(long eventId, long now) {
        jdbc.update("UPDATE verbatim_outbox SET status = 'dead', processed_at = ? WHERE event_id = ?", now, eventId);
    }

    /** 指数退避到期时间（base 左移已试次数-1：base/base×2/base×4…）。 */
    public void scheduleRetry(long eventId, long at) {
        jdbc.update("UPDATE verbatim_outbox SET next_retry_at = ? WHERE event_id = ?", at, eventId);
    }

    /** 死信重排：dead → pending、retry_count 归零、立即可试；vbId null = 全量。返回重排队行数。
     *  原文行只增不改、无同名 upsert 重排路（条目面死信的天然恢复口），故重排是
     *  原文死信的唯一恢复路径——service 面保留，HTTP 面不设（随条目面 /outbox/requeue
     *  退役口径：管理操作不进公开 API）。 */
    public int requeueDead(String vbId) {
        if (vbId == null) {
            return jdbc.update(
                    "UPDATE verbatim_outbox SET status = 'pending', retry_count = 0, next_retry_at = NULL, processed_at = NULL "
                            + "WHERE status = 'dead'");
        }
        return jdbc.update(
                "UPDATE verbatim_outbox SET status = 'pending', retry_count = 0, next_retry_at = NULL, processed_at = NULL "
                        + "WHERE status = 'dead' AND vb_id = ?", vbId);
    }
}
