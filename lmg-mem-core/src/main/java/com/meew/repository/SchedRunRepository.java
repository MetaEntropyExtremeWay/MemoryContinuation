package com.meew.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * sched_run 表数据访问：执行历史（遥测，非记忆）。行唯一写入方是宿主执行收尾
 * （POST /sched-runs），本仓库只收 SQL——校验与滚动清理的编排归 ScheduleService。
 */
@Repository
public class SchedRunRepository {

    private final JdbcTemplate jdbc;

    public SchedRunRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 一行一次执行；列名 trigger_kind 在行形状里保持物理名（API 面的 trigger 映射归调用方）。
     *  遥测三列（v11）：flowSnapshot 纯文本；llmBreakdown / skills 是 JSON 文本（::jsonb 落库，
     *  NULL 直落——「未产出」由调用方表达为 null）。 */
    public void insert(String runId, String taskId, String triggerKind, String status,
                       long startedAt, long finishedAt, String output, String failureReason,
                       String flowSnapshot, String llmBreakdown, String skills) {
        jdbc.update("""
                INSERT INTO sched_run
                  (run_id, task_id, trigger_kind, status, started_at, finished_at, output, failure_reason,
                   flow_snapshot, llm_breakdown, skills)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                """, runId, taskId, triggerKind, status, startedAt, finishedAt,
                output == null ? "" : output, failureReason, flowSnapshot, llmBreakdown, skills);
    }

    /** 滚动清理：保留该任务最新 keep 条（started_at DESC, run_id DESC），超额旧行删除。
     *  挂在写入路径顺带执行，不为此起独立 worker。 */
    public void deleteBeyondRetention(String taskId, int keep) {
        jdbc.update("""
                DELETE FROM sched_run WHERE task_id = ? AND run_id NOT IN (
                    SELECT run_id FROM sched_run WHERE task_id = ?
                    ORDER BY started_at DESC, run_id DESC LIMIT ?)
                """, taskId, taskId, keep);
    }

    /** 历史读面分页（与 /memories/list 同口径 limit/offset）。遥测 JSONB 列 ::text 读出
     *  （行形状保持纯 Java 类型，JSON 解析归 service）。 */
    public List<Map<String, Object>> pageByTask(String taskId, int limit, int offset) {
        return jdbc.queryForList("""
                SELECT run_id, task_id, trigger_kind, status, started_at, finished_at, output, failure_reason,
                       flow_snapshot, llm_breakdown::text AS llm_breakdown, skills::text AS skills
                FROM sched_run WHERE task_id = ?
                ORDER BY started_at DESC, run_id DESC LIMIT ? OFFSET ?
                """, taskId, limit, offset);
    }

    public long countByTask(String taskId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM sched_run WHERE task_id = ?", Long.class, taskId);
        return n == null ? 0 : n;
    }

    /** 任务条目销毁时清执行历史（治理流要求先清 runs 再放行销毁）。 */
    public int deleteByTask(String taskId) {
        return jdbc.update("DELETE FROM sched_run WHERE task_id = ?", taskId);
    }
}
