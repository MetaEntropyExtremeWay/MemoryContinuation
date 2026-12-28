package com.meew.service;

import com.meew.exception.BadRequestException;
import com.meew.exception.NotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * flow 资产运行结果收口：kernel 的成功 / fallback 由 daemon best-effort 回报，mem 原子更新
 * success_streak / fallback_count；candidate 连续成功 3 次升 stable。
 *
 * 计数是资产运行属性，不是任务运行态——不写 sched runtime，也不 bump content version。
 */
@Service
public class FlowRuntimeService {

    static final int STABLE_THRESHOLD = 3;

    private final JdbcTemplate db;

    public FlowRuntimeService(JdbcTemplate db) {
        this.db = db;
    }

    public void record(String contextId, String name, String result) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if (name == null || name.isBlank()) {
            throw new BadRequestException("name is required");
        }
        if (!"success".equals(result) && !"fallback".equals(result)) {
            throw new BadRequestException("result must be success or fallback");
        }

        List<Map<String, Object>> rows = db.queryForList(
                "SELECT mem_id FROM memories WHERE context_id = ? AND name = ? "
                        + "AND kind = 'flow' AND status = 'active'",
                contextId, name);
        if (rows.isEmpty()) {
            throw new NotFoundException("flow not found: " + name);
        }
        String memId = String.valueOf(rows.get(0).get("mem_id"));

        if ("success".equals(result)) {
            db.update("""
                    UPDATE memories SET meta = jsonb_set(
                      jsonb_set(
                        jsonb_set(meta, '{success_streak}',
                          to_jsonb(COALESCE((meta->>'success_streak')::int, 0) + 1)),
                        '{last_verified_at}', to_jsonb(?::bigint)),
                      '{flow_status}', to_jsonb(
                        CASE WHEN COALESCE(meta->>'flow_status', 'candidate') = 'candidate'
                                  AND COALESCE((meta->>'success_streak')::int, 0) + 1 >= ?
                             THEN 'stable'
                             ELSE COALESCE(meta->>'flow_status', 'candidate') END))
                    WHERE mem_id = ?
                    """, System.currentTimeMillis(), STABLE_THRESHOLD, memId);
        } else {
            db.update("""
                    UPDATE memories SET meta = jsonb_set(
                      jsonb_set(meta, '{success_streak}', to_jsonb(0)),
                      '{fallback_count}',
                      to_jsonb(COALESCE((meta->>'fallback_count')::int, 0) + 1))
                    WHERE mem_id = ?
                    """, memId);
        }
    }
}
