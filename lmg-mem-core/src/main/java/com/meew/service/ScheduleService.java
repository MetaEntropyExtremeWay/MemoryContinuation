package com.meew.service;

import com.meew.service.schedule.ScheduleDefinitionPolicy;
import com.meew.service.schedule.ScheduleEdgeService;
import com.meew.service.schedule.ScheduleListView;
import com.meew.service.schedule.ScheduleRuntimeService;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 定时任务 API 门面：保留既有方法签名与 API record，内部委托定义 / 清单 / 运行时 / 依赖边服务。
 *
 * 任务 = kind=funcall 记忆条目 + meta.schedule 键组；调度表达解析与运行时迁移归宿主调度核。
 */
@Service
public class ScheduleService {

    private final ScheduleListView view;
    private final ScheduleDefinitionPolicy definition;
    private final ScheduleRuntimeService runtime;
    private final ScheduleEdgeService edge;

    public ScheduleService(ScheduleListView view, ScheduleDefinitionPolicy definition,
                           ScheduleRuntimeService runtime, ScheduleEdgeService edge) {
        this.view = view;
        this.definition = definition;
        this.runtime = runtime;
        this.edge = edge;
    }

    /** 任务提交判定（写面唯一谓词）。 */
    public boolean isTask(Map<String, Object> meta) {
        return definition.isTask(meta);
    }

    public Map<String, Object> prepareCreate(String contextId, String kind, String value, Map<String, Object> meta) {
        return definition.prepareCreate(contextId, kind, value, meta);
    }

    public Map<String, Object> prepareUpdate(String contextId, String kind, String effectiveValue,
                                             Map<String, Object> submission) {
        return definition.prepareUpdate(contextId, kind, effectiveValue, submission);
    }

    public void maintainEdges(String taskMemId, String contextId, String effectiveValue) {
        edge.maintainEdges(taskMemId, contextId, effectiveValue);
    }

    public void onTaskDestroyed(String memId) {
        edge.onTaskDestroyed(memId);
    }

    /** /scheds 清单行：定义 + 运行时状态一次出。 */
    public record SchedItem(String taskId, String contextId, String kind, String name,
                            String doc, Map<String, Object> meta,
                            String bodyKind, String flowName, String flowBind, boolean flowFallback) {}

    public record SchedListResult(long total, List<SchedItem> items) {}

    public SchedListResult listScheds(String status, String name, String type, String contextId, int limit, int offset) {
        ScheduleListView.ViewListResult q = view.listScheds(status, name, type, contextId, limit, offset);
        return new SchedListResult(q.total(), q.items().stream()
                .map(i -> new SchedItem(i.taskId(), i.contextId(), i.kind(), i.name(), i.doc(), i.meta(),
                        i.bodyKind(), i.flowName(), i.flowBind(), i.flowFallback()))
                .toList());
    }

    /** 执行历史行（API 面 trigger ↔ 物理列 trigger_kind 的映射在运行时服务收口）。 */
    public record SchedRunRow(String runId, String taskId, String trigger, String status,
                              long startedAt, Long finishedAt, String output, String failureReason,
                              String flowSnapshot, Map<String, Object> llmBreakdown,
                              List<Map<String, Object>> skills) {}

    public record SchedRunResult(long total, List<SchedRunRow> runs) {}

    public SchedRunResult runsForTask(String taskId, int limit, int offset) {
        ScheduleRuntimeService.RunResult q = runtime.runsForTask(taskId, limit, offset);
        return new SchedRunResult(q.total(), q.runs().stream()
                .map(r -> new SchedRunRow(r.runId(), r.taskId(), r.trigger(), r.status(),
                        r.startedAt(), r.finishedAt(), r.output(), r.failureReason(),
                        r.flowSnapshot(), r.llmBreakdown(), r.skills()))
                .toList());
    }

    public String writeRun(String taskId, String trigger, String status, Long startedAt, Long finishedAt,
                           String output, String failureReason, String flowSnapshot,
                           Map<String, Object> llmBreakdown, List<Map<String, Object>> skills) {
        return runtime.writeRun(taskId, trigger, status, startedAt, finishedAt, output, failureReason,
                flowSnapshot, llmBreakdown, skills);
    }

    /** 滚动事件（组合单元；at epoch ms）。 */
    public record RuntimeEvent(String code, long at, String detail) {}

    public int runtimePatch(String taskId, Integer version, Long nextFire, String status,
                            String lockedBy, Long lockHeartbeat, boolean releaseLease,
                            Integer callsDelta, Integer winsDelta, List<RuntimeEvent> events) {
        List<ScheduleRuntimeService.RuntimeEvent> mapped = events == null ? null : events.stream()
                .map(e -> new ScheduleRuntimeService.RuntimeEvent(e.code(), e.at(), e.detail()))
                .toList();
        return runtime.runtimePatch(taskId, version, nextFire, status, lockedBy, lockHeartbeat,
                releaseLease, callsDelta, winsDelta, mapped);
    }

    /** 补丁组合（纯函数，单测直调）；实现在 ScheduleRuntimeService。 */
    static void composeRuntimePatch(Map<String, Object> meta, Long nextFire, String status,
                                    String lockedBy, Long lockHeartbeat, boolean releaseLease,
                                    Integer callsDelta, Integer winsDelta, List<RuntimeEvent> events,
                                    int eventsRetention) {
        List<ScheduleRuntimeService.RuntimeEvent> mapped = events == null ? null : events.stream()
                .map(e -> new ScheduleRuntimeService.RuntimeEvent(e.code(), e.at(), e.detail()))
                .toList();
        ScheduleRuntimeService.composeRuntimePatch(meta, nextFire, status, lockedBy, lockHeartbeat,
                releaseLease, callsDelta, winsDelta, mapped, eventsRetention);
    }
}
