package com.meew.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 收尾事件队列 SQL 面：入队 / claim（租约）/ 落定 / 回放取走 / project 派生。
 * 状态机与租约时长校验在 CloseoutEventService，此处只收执行；行以原始形状
 * 返回（JSONB 列以 ::text 出库），记录形状归服务。
 */
@Repository
public class CloseoutEventRepository {

    private final JdbcTemplate jdbc;

    public CloseoutEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 入队结果：dedup=true = 幂等命中既有在飞事件（未新建，created_at 为既有行值）。 */
    public record EnqueueResult(long eventId, long createdAt, boolean dedup) {}

    /** 入队 pending 事件（同 context 在飞去重）：已有 pending/claimed 事件时幂等命中
     *  返回既有 event_id，不新建。ON CONFLICT 打在飞部分唯一索引上，原子无竞态；
     *  DO NOTHING 后在飞行恰好被并发消费落定（SELECT 落空）时重试一次插入。 */
    public EnqueueResult enqueue(String contextId, String projectId, String payloadJson, long now) {
        for (int attempt = 0; attempt < 2; attempt++) {
            List<Map<String, Object>> inserted = jdbc.queryForList("""
                    INSERT INTO closeout_event (context_id, project_id, payload, created_at)
                    VALUES (?, ?, ?::jsonb, ?)
                    ON CONFLICT (context_id) WHERE status IN ('pending', 'claimed') DO NOTHING
                    RETURNING event_id, created_at
                    """, contextId, projectId, payloadJson, now);
            if (!inserted.isEmpty()) {
                Map<String, Object> row = inserted.get(0);
                return new EnqueueResult(asLong(row.get("event_id")), asLong(row.get("created_at")), false);
            }
            List<Map<String, Object>> existing = jdbc.queryForList("""
                    SELECT event_id, created_at FROM closeout_event
                    WHERE context_id = ? AND status IN ('pending', 'claimed')
                    ORDER BY event_id LIMIT 1
                    """, contextId);
            if (!existing.isEmpty()) {
                Map<String, Object> row = existing.get(0);
                return new EnqueueResult(asLong(row.get("event_id")), asLong(row.get("created_at")), true);
            }
        }
        throw new IllegalStateException("closeout-event enqueue race exhausted for context " + contextId);
    }

    private static long asLong(Object v) {
        return ((Number) v).longValue();
    }

    /**
     * 原子领走一条可消费事件（FIFO）：pending 或租约过期的 claimed（回收重投，
     * attempts 累加）；FOR UPDATE SKIP LOCKED 防多实例并发双领。空结果 = 队列无
     * 到期事件。SET 与子查询的参数按 SQL 文本顺序绑定（now / claimer / 租约截止）。
     */
    public List<Map<String, Object>> claimNext(long now, long leaseExpiryBefore, String claimer) {
        return claimNext(now, leaseExpiryBefore, claimer, null, null);
    }

    /**
     * 分片版 claim（两参都 null = 上面的全局 FIFO，旧调用方零变化）：只领
     * {@code ((hashtext(coalesce(project_id,'')) % n) + n) % n = i} 的行——同
     * project 恒同片、片内 event_id 序 = 入队序，N 片并行消费时同 project 天然
     * 串行（收尾评估读沿链既有域名对齐命名，跨片并发即各起新名裂域）。hashtext
     * 可负故双取模归一；project 派生为 null 的行（直挂 root 会话）以空串哈希
     * 落入确定片。分片参数已在服务层校验（int 有界），内联拼 SQL 无注入面。
     */
    public List<Map<String, Object>> claimNext(long now, long leaseExpiryBefore, String claimer,
                                               Integer shardIndex, Integer shardCount) {
        String predicate = shardCount == null ? ""
                : " AND ((hashtext(coalesce(project_id, '')) % " + shardCount + ") + " + shardCount
                        + ") % " + shardCount + " = " + shardIndex;
        return jdbc.queryForList("""
                UPDATE closeout_event SET
                  status = 'claimed', claimed_at = ?, claimed_by = ?, attempts = attempts + 1
                WHERE event_id = (
                    SELECT event_id FROM closeout_event
                    WHERE (status = 'pending' OR (status = 'claimed' AND claimed_at < ?))%s
                    ORDER BY event_id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                RETURNING event_id, context_id, project_id, payload::text AS payload_json,
                          attempts, claimed_at, created_at
                """.formatted(predicate), now, claimer, leaseExpiryBefore);
    }

    /** 落定（done / failed）：仅 claimed 态可落定，返回生效行数（0 = 状态不符）。 */
    public int markDone(long eventId, String status, String resultJson, long now) {
        return jdbc.update("""
                UPDATE closeout_event SET status = ?, consumed_at = ?, result = ?::jsonb
                WHERE event_id = ? AND status = 'claimed'
                """, status, now, resultJson, eventId);
    }

    /** 回放取走（take 语义）：未回放的终态行按 consumed_at 升序取走并落 delivered_at；
     *  projectId 为 null = 不过滤 project（admin 面 / 单 project 部署）。 */
    public List<Map<String, Object>> takeUndelivered(String projectId, long now) {
        if (projectId == null) {
            return jdbc.queryForList("""
                    UPDATE closeout_event SET delivered_at = ?
                    WHERE status IN ('done', 'failed') AND delivered_at IS NULL
                    RETURNING event_id, context_id, project_id, status,
                              result::text AS result_json, consumed_at, created_at
                    """, now);
        }
        return jdbc.queryForList("""
                UPDATE closeout_event SET delivered_at = ?
                WHERE status IN ('done', 'failed') AND delivered_at IS NULL AND project_id = ?
                RETURNING event_id, context_id, project_id, status,
                          result::text AS result_json, consumed_at, created_at
                """, now, projectId);
    }

    /** 最近 project 祖先（链上首个 layer=project 节点；直挂 /root 无则 NULL）。
     *  每节点单亲——递归链即逐级上行，LIMIT 1 = 最近；path 数组防环与链闭包同款。 */
    public String deriveProjectId(String contextId) {
        List<String> ids = jdbc.queryForList("""
                WITH RECURSIVE chain(context_id, parent_id, layer, path) AS (
                    SELECT context_id, parent_id, layer, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, c.parent_id, c.layer, ch.path || c.context_id
                    FROM contexts c JOIN chain ch ON c.context_id = ch.parent_id
                    WHERE c.context_id <> ALL(ch.path)
                )
                SELECT context_id FROM chain WHERE layer = 'project' LIMIT 1
                """, String.class, contextId);
        return ids.isEmpty() ? null : ids.get(0);
    }
}
