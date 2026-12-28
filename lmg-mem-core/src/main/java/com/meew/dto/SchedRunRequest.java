package com.meew.dto;

import java.util.List;
import java.util.Map;

/**
 * POST /sched-runs 请求体（run 行写入——宿主执行收尾时调；run 行唯一写方是宿主）。
 * finished_at 缺省 = started_at（missed / skipped 起止同刻）。
 * 遥测三字段可选：flow_snapshot 意图态流程路径的方案快照
 * （流程 DSL 文本）；llm_breakdown
 * 按阶段 LLM 用量 {stage: {calls, promptTokens, completionTokens}}（stage 开放词表）；
 * skills 本 run 实际使用的技能与版本 [{name, version}]。
 */
public record SchedRunRequest(
        String task_id,
        String trigger,
        String status,
        Long started_at,
        Long finished_at,
        String output,
        String failure_reason,
        String flow_snapshot,
        Map<String, Object> llm_breakdown,
        List<Map<String, Object>> skills) {
}
