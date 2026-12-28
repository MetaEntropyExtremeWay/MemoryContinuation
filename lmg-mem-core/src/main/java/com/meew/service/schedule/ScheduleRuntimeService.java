package com.meew.service.schedule;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.config.ScheduleProperties;
import com.meew.exception.BadRequestException;
import com.meew.exception.ConflictException;
import com.meew.exception.NotFoundException;
import com.meew.repository.MemoryRepository;
import com.meew.repository.SchedRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 调度运行时面：/scheds/runtime 的 CAS 补丁、run 行写入与历史分页。
 *
 * 只做运行时写回与遥测；任务定义归 ScheduleDefinitionPolicy，清单归 ScheduleListView。
 */
@Service
public class ScheduleRuntimeService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleRuntimeService.class);
    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};
    private static final Set<String> RUN_TRIGGERS = Set.of("scheduled", "run-now");
    private static final Set<String> RUN_STATUSES = Set.of("ok", "failed", "missed", "skipped");

    private static final Map<String, Set<String>> RUNTIME_TRANSITIONS = Map.of(
            "armed", Set.of("fired", "running", "suspended"),
            "fired", Set.of("running", "armed", "suspended"),
            "running", Set.of("done", "failed", "armed", "suspended"),
            "suspended", Set.of("armed"),
            "done", Set.of(),
            "failed", Set.of());

    private final MemoryRepository mems;
    private final SchedRunRepository runs;
    private final ObjectMapper json;
    private final ScheduleProperties cfg;
    private final ScheduleDefinitionPolicy definition;

    public ScheduleRuntimeService(MemoryRepository mems, SchedRunRepository runs, ObjectMapper json,
                                  ScheduleProperties cfg, ScheduleDefinitionPolicy definition) {
        this.mems = mems;
        this.runs = runs;
        this.json = json;
        this.cfg = cfg;
        this.definition = definition;
    }

    /** 滚动事件（组合单元；at epoch ms）。 */
    public record RuntimeEvent(String code, long at, String detail) {}

    public record RunRow(String runId, String taskId, String trigger, String status,
                         long startedAt, Long finishedAt, String output, String failureReason,
                         String flowSnapshot, Map<String, Object> llmBreakdown,
                         List<Map<String, Object>> skills) {}

    public record RunResult(long total, List<RunRow> runs) {}

    @Transactional(readOnly = true)
    public RunResult runsForTask(String taskId, int limit, int offset) {
        requireTask(taskId);
        long total = runs.countByTask(taskId);
        List<RunRow> rows = runs.pageByTask(taskId, limit, offset).stream()
                .map(r -> new RunRow(
                        (String) r.get("run_id"), (String) r.get("task_id"), (String) r.get("trigger_kind"),
                        (String) r.get("status"),
                        ((Number) r.get("started_at")).longValue(),
                        r.get("finished_at") == null ? null : ((Number) r.get("finished_at")).longValue(),
                        (String) r.get("output"), (String) r.get("failure_reason"),
                        (String) r.get("flow_snapshot"),
                        fromJsonOrNull((String) r.get("llm_breakdown")),
                        fromJsonListOrNull((String) r.get("skills"))))
                .toList();
        return new RunResult(total, rows);
    }

    @Transactional
    public String writeRun(String taskId, String trigger, String status, Long startedAt, Long finishedAt,
                           String output, String failureReason, String flowSnapshot,
                           Map<String, Object> llmBreakdown, List<Map<String, Object>> skills) {
        List<Map<String, Object>> rows = requireTask(taskId);
        if (!"active".equals(rows.get(0).get("status"))) {
            throw new BadRequestException("task is not active: " + taskId);
        }
        if (trigger == null || !RUN_TRIGGERS.contains(trigger)) {
            throw new BadRequestException("trigger must be one of scheduled/run-now");
        }
        if (status == null || !RUN_STATUSES.contains(status)) {
            throw new BadRequestException("status must be one of ok/failed/missed/skipped");
        }
        if (startedAt == null || startedAt < 0) {
            throw new BadRequestException("started_at is required (epoch ms)");
        }
        long fin = finishedAt == null ? startedAt : finishedAt; // missed / skipped 起止同刻
        if (fin < startedAt) {
            throw new BadRequestException("finished_at must be >= started_at");
        }
        if (llmBreakdown != null && llmBreakdown.values().stream().anyMatch(v -> !(v instanceof Map))) {
            throw new BadRequestException("llm_breakdown values must be objects: {stage: {calls, promptTokens, completionTokens}}");
        }
        String breakdownJson = llmBreakdown == null ? null : toJson(llmBreakdown);
        String skillsJson = skills == null ? null : toJsonList(skills);
        String runId = UUID.randomUUID().toString();
        runs.insert(runId, taskId, trigger, status, startedAt, fin, output, failureReason,
                flowSnapshot, breakdownJson, skillsJson);
        runs.deleteBeyondRetention(taskId, cfg.runsRetention());
        log.info("sched_run task={} run={} trigger={} status={}", taskId, runId, trigger, status);
        return runId;
    }

    @Transactional
    public int runtimePatch(String taskId, Integer version, Long nextFire, String status,
                            String lockedBy, Long lockHeartbeat, boolean releaseLease,
                            Integer callsDelta, Integer winsDelta, List<RuntimeEvent> events) {
        List<Map<String, Object>> taskRow = requireTask(taskId);
        if (!"active".equals(taskRow.get(0).get("status"))) {
            throw new BadRequestException("task is not active: " + taskId);
        }
        if (version == null) {
            throw new BadRequestException("version is required (optimistic-lock CAS; read it from /scheds meta.version)");
        }
        boolean any = nextFire != null || status != null || lockedBy != null || lockHeartbeat != null
                || releaseLease || callsDelta != null || winsDelta != null || (events != null && !events.isEmpty());
        if (!any) {
            throw new BadRequestException("empty runtime patch: give at least one of next_fire/status/lease/counters/events");
        }
        if (nextFire != null && nextFire <= 0) {
            throw new BadRequestException("next_fire must be a positive epoch-ms number");
        }
        if (status != null && !ScheduleValues.TASK_STATUSES.contains(status)) {
            throw new BadRequestException("status must be one of armed/fired/running/done/failed/suspended");
        }
        if ((callsDelta != null && callsDelta < 0) || (winsDelta != null && winsDelta < 0)) {
            throw new BadRequestException("calls_delta/wins_delta must be >= 0");
        }
        if (events != null) {
            for (RuntimeEvent e : events) {
                if (e.code() == null || e.code().isBlank() || e.at() <= 0) {
                    throw new BadRequestException("event requires code and positive at (epoch ms)");
                }
            }
        }
        List<Map<String, Object>> rows = mems.lockRowForRuntime(taskId, version);
        if (rows.isEmpty()) {
            throw new ConflictException("version conflict on task " + taskId + ": re-read /scheds and retry");
        }
        Map<String, Object> meta = fromJson((String) rows.get(0).get("meta_json"));
        if (status != null) {
            String cur = meta.get("status") instanceof String s ? s : null;
            Set<String> allowed = cur == null ? Set.of() : RUNTIME_TRANSITIONS.getOrDefault(cur, Set.of());
            if (!allowed.contains(status)) {
                throw new BadRequestException("illegal task status transition: " + cur + " -> " + status);
            }
        }
        composeRuntimePatch(meta, nextFire, status, lockedBy, lockHeartbeat, releaseLease,
                callsDelta, winsDelta, events, cfg.eventsRetention());
        mems.writeMetaLocked(taskId, toJson(meta), System.currentTimeMillis());
        log.info("sched_runtime task={} version={}->{} status={} next_fire={} lease={} events={}",
                taskId, version, version + 1, status, nextFire, releaseLease ? "release" : lockedBy,
                events == null ? 0 : events.size());
        return version + 1;
    }

    /** 补丁组合（纯函数，锁内调用）：set 键直写、租约摘除删键、计数 +=、events 追加后截尾。 */
    public static void composeRuntimePatch(Map<String, Object> meta, Long nextFire, String status,
                                    String lockedBy, Long lockHeartbeat, boolean releaseLease,
                                    Integer callsDelta, Integer winsDelta, List<RuntimeEvent> events,
                                    int eventsRetention) {
        if (nextFire != null) {
            meta.put("next_fire", nextFire);
        }
        if (status != null) {
            meta.put("status", status);
        }
        if (lockedBy != null) {
            meta.put("locked_by", lockedBy);
        }
        if (lockHeartbeat != null) {
            meta.put("lock_heartbeat", lockHeartbeat);
        }
        if (releaseLease) {
            meta.remove("locked_by");
            meta.remove("lock_heartbeat");
        }
        if (callsDelta != null) {
            meta.put("calls", intAt(meta, "calls") + callsDelta);
        }
        if (winsDelta != null) {
            meta.put("wins", intAt(meta, "wins") + winsDelta);
        }
        if (events != null && !events.isEmpty()) {
            List<Object> list = meta.get("events") instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>();
            for (RuntimeEvent e : events) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("code", e.code());
                m.put("at", e.at());
                if (e.detail() != null) {
                    m.put("detail", e.detail());
                }
                list.add(m);
            }
            List<Object> capped = list.size() > eventsRetention
                    ? new ArrayList<>(list.subList(list.size() - eventsRetention, list.size()))
                    : list;
            meta.put("events", capped);
        }
    }

    private static int intAt(Map<String, Object> meta, String key) {
        return meta.get(key) instanceof Number n ? n.intValue() : 0;
    }

    /** 条目存在且是任务：不存在 404、非任务 400；返回定位行。 */
    private List<Map<String, Object>> requireTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw new BadRequestException("task is required (task mem_id)");
        }
        List<Map<String, Object>> rows = mems.itemRowById(taskId);
        if (rows.isEmpty()) {
            throw new NotFoundException("task not found: " + taskId);
        }
        if (!definition.isTask(fromJson((String) rows.get(0).get("meta_json")))) {
            throw new BadRequestException("not a scheduled task: " + taskId);
        }
        return rows;
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }

    private Map<String, Object> fromJsonOrNull(String s) {
        if (s == null) return null;
        try {
            return json.readValue(s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored llm_breakdown is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }

    private List<Map<String, Object>> fromJsonListOrNull(String s) {
        if (s == null) return null;
        try {
            return json.readValue(s, new TypeReference<List<Map<String, Object>>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored skills is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }

    private String toJsonList(List<Map<String, Object>> list) {
        try {
            return json.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            throw new BadRequestException("skills is not serializable: " + e.getOriginalMessage());
        }
    }

    private String toJson(Map<String, Object> m) {
        try {
            return json.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("meta is not serializable: " + e.getOriginalMessage(), e);
        }
    }
}
