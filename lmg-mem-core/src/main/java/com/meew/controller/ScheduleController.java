package com.meew.controller;

import com.meew.dto.SchedListResponse;
import com.meew.dto.SchedRunCreatedResponse;
import com.meew.dto.SchedRunListResponse;
import com.meew.dto.SchedRunRequest;
import com.meew.dto.SchedRuntimeRequest;
import com.meew.dto.SchedRuntimeResponse;
import com.meew.exception.BadRequestException;
import com.meew.service.AuditService;
import com.meew.service.ScheduleService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 定时任务薄端点（零 path 参数——标识一律 query / body）：/scheds 清单（调度核对账
 * 与管理面共用）、/sched-runs 执行历史读 + run 行写入（宿主执行收尾唯一写方）。
 * 任务定义的写 / 删不在薄端点——走既有 skill-save / destroy 写面（任务 = 记忆条目）。
 * 读面不审计不强化（同 list 管理面口径）；run 行写入审计（写事件，即时提交语义）。
 */
@RestController
public class ScheduleController {

    private final ScheduleService schedule;
    private final AuditService auditLog;

    public ScheduleController(ScheduleService schedule, AuditService auditLog) {
        this.schedule = schedule;
        this.auditLog = auditLog;
    }

    /** 任务清单：meta 带 schedule 键的 active 条目；可按任务生命周期 status（meta 键，
     *  armed/…）、name 词面（ILIKE 包含）、调度形态 type（cron/at/every）过滤 + 分页。
     *  context_id = 归属过滤（subtree：该 context 及其任意深度子层）：任务天生带
     *  context_id = 归属，宿主只拉自己的 project 子树——全量返回再宿主侧过滤会把其他
     *  project 的数据暴露给宿主，破坏数据隔离；不带 = 平台管理面全量口径（托管形态收
     *  平台 token 后面，见设计文档授权节）。 */
    @GetMapping("/scheds")
    public SchedListResponse scheds(@RequestParam(required = false) String status,
                                    @RequestParam(required = false) String name,
                                    @RequestParam(required = false) String type,
                                    @RequestParam(required = false) String context_id,
                                    @RequestParam(required = false, defaultValue = "50") Integer limit,
                                    @RequestParam(required = false, defaultValue = "0") Integer offset) {
        if (limit < 1 || limit > 200) {
            throw new BadRequestException("limit must be 1..200");
        }
        if (offset < 0) {
            throw new BadRequestException("offset must be >= 0");
        }
        ScheduleService.SchedListResult r = schedule.listScheds(status, name, type, context_id, limit, offset);
        return new SchedListResponse(r.total(), r.items().stream()
                .map(it -> new SchedListResponse.Item(it.taskId(), it.contextId(), it.kind(),
                        it.name(), it.doc(), it.meta(),
                        it.bodyKind(), it.flowName(), it.flowBind(), it.flowFallback()))
                .toList());
    }

    /** 执行历史分页：task 必填（任务条目 mem_id）；started_at DESC。 */
    @GetMapping("/sched-runs")
    public SchedRunListResponse schedRuns(@RequestParam String task,
                                          @RequestParam(required = false, defaultValue = "50") Integer limit,
                                          @RequestParam(required = false, defaultValue = "0") Integer offset) {
        if (limit < 1 || limit > 200) {
            throw new BadRequestException("limit must be 1..200");
        }
        if (offset < 0) {
            throw new BadRequestException("offset must be >= 0");
        }
        ScheduleService.SchedRunResult r = schedule.runsForTask(task, limit, offset);
        return new SchedRunListResponse(r.total(), r.runs().stream()
                .map(x -> new SchedRunListResponse.Run(x.runId(), x.taskId(), x.trigger(), x.status(),
                        x.startedAt(), x.finishedAt(), x.output(), x.failureReason(),
                        x.flowSnapshot(), x.llmBreakdown(), x.skills()))
                .toList());
    }

    /** run 行写入（宿主执行收尾）：校验 + 落行 + 滚动清理（保留最新 runs-retention 条）。 */
    @PostMapping("/sched-runs")
    public SchedRunCreatedResponse writeRun(@RequestBody(required = false) SchedRunRequest req) {
        if (req == null) {
            throw new BadRequestException("body is required: {task_id, trigger, status, started_at, ...}");
        }
        String runId = schedule.writeRun(req.task_id(), req.trigger(), req.status(),
                req.started_at(), req.finished_at(), req.output(), req.failure_reason(),
                req.flow_snapshot(), req.llm_breakdown(), req.skills());
        auditLog.insert("sched_run", req.task_id(), null, null, null, true, null);
        return new SchedRunCreatedResponse(runId);
    }

    /** 调度核运行时键补丁（version CAS）：next_fire / 状态迁移 / 租约 / events 追加 / 计数
     *  增量。调度核专用写面——外部写面（skill-save）对同一组键只读保留。 */
    @PostMapping("/scheds/runtime")
    public SchedRuntimeResponse runtime(@RequestBody(required = false) SchedRuntimeRequest req) {
        if (req == null) {
            throw new BadRequestException("body is required: {task_id, version, ...patch fields}");
        }
        List<ScheduleService.RuntimeEvent> events = req.events() == null ? null : req.events().stream()
                .map(e -> new ScheduleService.RuntimeEvent(e.code(), e.at() == null ? 0 : e.at(), e.detail()))
                .toList();
        int newVersion = schedule.runtimePatch(req.task_id(), req.version(), req.next_fire(), req.status(),
                req.locked_by(), req.lock_heartbeat(), Boolean.TRUE.equals(req.release_lease()),
                req.calls_delta(), req.wins_delta(), events);
        auditLog.insert("sched_runtime", req.task_id(), null, null, null, true, null);
        return new SchedRuntimeResponse(newVersion);
    }
}
