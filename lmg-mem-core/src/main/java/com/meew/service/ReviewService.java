package com.meew.service;

import com.meew.exception.ConflictException;
import com.meew.exception.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 治理人工审核队列：decideForget=REVIEW 的销毁请求入队待批。
 * 纯队列 CRUD，不依赖 write 域——审批里真正执行销毁的编排在 api 层
 * （ReviewsController 调 MemoryService.destroyApproved，对齐强化 / 审计的
 * 组合层先例，lifecycle ↔ write 不成环）。入队发生在 destroy 业务事务回滚
 * 之后（api 层 catch ReviewRequired），即时提交不被回卷；reason 泛化，
 * 晋升审核（reason='promotion'，promote 的 REVIEW 裁决）共用本表。
 */
@Service
public class ReviewService {

    private static final Logger log = LoggerFactory.getLogger(ReviewService.class);

    /** 队列行（mem_id + reason 定位一条请求；status 终态不可逆，重批 = 新请求）。 */
    public record Review(long id, String memId, String reason, String status, long createdAt, Long decidedAt) {}

    private final JdbcTemplate jdbc;

    public ReviewService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 入队；同 mem+reason 已有 pending 不重复（重复销毁尝试幂等）；返回队列 id。 */
    public long enqueue(String memId, String reason) {
        // queryForList 而非 queryForObject：无既有 pending 行是常态，后者空结果抛异常
        List<Long> existing = jdbc.queryForList("""
                SELECT id FROM review_queue WHERE mem_id = ? AND reason = ? AND status = 'pending' LIMIT 1
                """, Long.class, memId, reason);
        if (!existing.isEmpty()) {
            log.info("review enqueue mem={} reason={} reuses pending #{}", memId, reason, existing.get(0));
            return existing.get(0);
        }
        long id = jdbc.queryForObject("""
                INSERT INTO review_queue (mem_id, reason, created_at) VALUES (?,?,?) RETURNING id
                """, Long.class, memId, reason, System.currentTimeMillis());
        log.info("review enqueued #{} mem={} reason={}", id, memId, reason);
        return id;
    }

    /** 列表：status 缺省 pending（管理面最常用）；'all' 看全部（近 100 条）。 */
    public List<Review> list(String status) {
        List<Map<String, Object>> rows = "all".equals(status)
                ? jdbc.queryForList("SELECT * FROM review_queue ORDER BY id DESC LIMIT 100")
                : jdbc.queryForList("SELECT * FROM review_queue WHERE status = ? ORDER BY id DESC LIMIT 100",
                        status == null || status.isBlank() ? "pending" : status);
        return rows.stream().map(ReviewService::toReview).toList();
    }

    public Review get(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM review_queue WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new NotFoundException("review not found");
        }
        return toReview(rows.get(0));
    }

    /** 置终态（approved / rejected）；已被决策过的行 → 409（重批走新请求）。 */
    public Review decide(long id, String decision) {
        int updated = jdbc.update(
                "UPDATE review_queue SET status = ?, decided_at = ? WHERE id = ? AND status = 'pending'",
                decision, System.currentTimeMillis(), id);
        if (updated == 0) {
            throw new ConflictException("review already decided: " + id, List.of());
        }
        return get(id);
    }

    private static Review toReview(Map<String, Object> r) {
        return new Review(((Number) r.get("id")).longValue(), (String) r.get("mem_id"),
                (String) r.get("reason"), (String) r.get("status"),
                ((Number) r.get("created_at")).longValue(),
                r.get("decided_at") == null ? null : ((Number) r.get("decided_at")).longValue());
    }
}
