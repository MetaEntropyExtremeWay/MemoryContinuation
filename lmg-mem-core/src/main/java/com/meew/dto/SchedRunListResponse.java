package com.meew.dto;

import java.util.List;
import java.util.Map;

/** GET /sched-runs 响应：单任务执行历史分页（started_at DESC）。遥测三字段可 NULL（v11）。 */
public record SchedRunListResponse(long total, List<Run> runs) {

    public record Run(String run_id, String task_id, String trigger, String status,
                      long started_at, Long finished_at, String output, String failure_reason,
                      String flow_snapshot,
                      Map<String, Object> llm_breakdown,
                      List<Map<String, Object>> skills) {
    }
}
