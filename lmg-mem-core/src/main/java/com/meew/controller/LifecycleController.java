package com.meew.controller;

import com.meew.service.AuditService;
import com.meew.service.LifecycleService;
import com.meew.dto.PromotionScanRequest;
import com.meew.dto.PromotionScanResponse;
import com.meew.dto.PromoteRequest;
import com.meew.dto.PromoteResponse;
import com.meew.dto.SessionEvaluatedRequest;
import com.meew.dto.SessionEvaluatedResponse;
import com.meew.dto.UnevaluatedSessionResponse;
import com.meew.exception.BadRequestException;
import com.meew.spi.AccessPolicy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * /lifecycle 晋升端点：会话收尾流的服务端半边——scan 报候选、
 * promote 克隆上行、session-evaluated 打「已评估」标（崩溃接力判重）、
 * unevaluated-sessions 列遗留未评估 session（启动接力消费）。与 /memories、
 * /contexts 前缀并列；职责仅 HTTP ↔ 领域层的参数搬运，阈值 / 克隆 /
 * 幂等 / 治理钩子在 LifecycleService。promote 逐条审计在业务事务外即时提交
 *（promoted=true / skipped 与 review=false，对齐 destroy 拒绝路径留痕口径）。
 */
@RestController
@RequestMapping("/lifecycle")
public class LifecycleController {

    private final LifecycleService lifecycle;
    private final AuditService auditLog;
    private final AccessPolicy access;

    public LifecycleController(LifecycleService lifecycle, AuditService auditLog, AccessPolicy access) {
        this.lifecycle = lifecycle;
        this.auditLog = auditLog;
        this.access = access;
    }

    /** session 层候选：activation > 该层 promotion-threshold 的 active 行（不强化——被列举非被使用）。 */
    @PostMapping("/promotion-scan")
    public PromotionScanResponse promotionScan(@RequestBody(required = false) PromotionScanRequest req) {
        access.checkReadIfPresent(req == null ? null : req.context_id());
        return PromotionScanResponse.from(lifecycle.promotionScan(req == null ? null : req.context_id()));
    }

    /**
     * 逐条克隆晋升（缺省 /root/main）；同名冲突跳过、治理 REVIEW 入队，均在结果里回报。
     * 写权限按显式 target 裁决；缺省目标（服务层补 /root/main）的裁决归部署形态的策略实现
     * （单机全放行；托管装配对缺省目标按 root 写权处理）。
     */
    @PostMapping("/promote")
    public PromoteResponse promote(@RequestBody(required = false) PromoteRequest req) {
        access.checkWriteIfPresent(req == null ? null : req.target());
        LifecycleService.PromoteResult r = lifecycle.promote(
                req == null ? null : req.mem_ids(), req == null ? null : req.target());
        for (LifecycleService.PromoteItem item : r.items()) {
            auditLog.insert("promote", item.memId(), r.target(), item.name(), item.kind(),
                    "promoted".equals(item.status()), null);
        }
        return PromoteResponse.from(r);
    }

    /** 会话收尾「已评估」打标（幂等）；0 候选的 session 也打——评估完成 ≠ 必有晋升。 */
    @PostMapping("/session-evaluated")
    public SessionEvaluatedResponse sessionEvaluated(@RequestBody(required = false) SessionEvaluatedRequest req) {
        String contextId = req == null ? null : req.context_id();
        access.checkWriteIfPresent(contextId);
        return new SessionEvaluatedResponse(contextId, lifecycle.markEvaluated(contextId));
    }

    /** 遗留未评估 session（created_at 升序，接力按时间先后处理）；limit 缺省 20、上限 100。 */
    @GetMapping("/unevaluated-sessions")
    public List<UnevaluatedSessionResponse> unevaluatedSessions(@RequestParam(required = false) Integer limit) {
        int n = limit == null ? 20 : limit;
        if (n < 1 || n > 100) {
            throw new BadRequestException("limit must be between 1 and 100");
        }
        return lifecycle.unevaluatedSessions(n).stream().map(UnevaluatedSessionResponse::from).toList();
    }
}
