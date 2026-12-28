package com.meew.controller;

import com.meew.dto.VerbatimBulkRequest;
import com.meew.dto.VerbatimBulkResponse;
import com.meew.dto.VerbatimSearchResponse;
import com.meew.service.AuditService;
import com.meew.service.VerbatimSearchService;
import com.meew.service.VerbatimService;
import com.meew.spi.AccessPolicy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/**
 * /verbatim 端点：原文层写（bulk）与读（检索 / 时间序）。职责仅 HTTP ↔ 领域层
 * 参数搬运；校验、召回、评分、附带、事务在 {@link VerbatimService} /
 * {@link VerbatimSearchService}。审计在业务事务之外即时提交（与 write 同口径：
 * 拒绝路径的留痕不随业务回滚被吞）。
 */
@RestController
@RequestMapping("/verbatim")
public class VerbatimController {

    private final VerbatimService verbatim;
    private final VerbatimSearchService verbatimSearch;
    private final AuditService auditLog;
    private final AccessPolicy access;

    public VerbatimController(VerbatimService verbatim, VerbatimSearchService verbatimSearch,
                              AuditService auditLog, AccessPolicy access) {
        this.verbatim = verbatim;
        this.verbatimSearch = verbatimSearch;
        this.auditLog = auditLog;
        this.access = access;
    }

    /** 追加一批原文行（全批一个事务，拒绝即整批）。 */
    @PostMapping("/bulk")
    public VerbatimBulkResponse bulk(@RequestBody VerbatimBulkRequest req) {
        access.checkWriteIfPresent(req.context_id());
        List<VerbatimService.Row> rows = req.rows() == null ? null : req.rows().stream()
                .map(r -> new VerbatimService.Row(r.turn_role(), r.text(), r.ts(), r.meta()))
                .toList();
        VerbatimService.BulkResult r = verbatim.bulkAppend(req.context_id(), rows);
        auditLog.insert("verbatim-write", null, req.context_id(), null, null, true, r.written());
        return new VerbatimBulkResponse(r.written(), r.vbIds());
    }

    /**
     * 原文检索（读窗 = 服务端配置 lmg.mem.verbatim.scope，缺省 auto——session 锚
     * 挂靠 project 子树；显式 scope 参数 self / descendants / auto 供 bench 选面，
     * lmg.mem.verbatim.scope-lock 可整参关掉）。读不加热（原文无 usage-driven
     * 机器），无 reinforce 钩子。
     */
    @GetMapping("/search")
    public VerbatimSearchResponse search(@RequestParam String q,
                                         @RequestParam String context_id,
                                         @RequestParam(required = false) String scope,
                                         @RequestParam(required = false) Integer topk,
                                         @RequestParam(required = false) Double min_score,
                                         @RequestParam(required = false) Integer clusters) {
        access.checkReadIfPresent(context_id);
        VerbatimSearchService.Outcome o = verbatimSearch.search(q, context_id, scope, topk, min_score, clusters);
        auditLog.insert("verbatim-search", null, context_id, null, null, !o.hits().isEmpty(), o.hits().size());
        return new VerbatimSearchResponse(o.hits().stream()
                .map(h -> new VerbatimSearchResponse.VerbatimHitResponse(h.vbId(), h.contextId(),
                        h.seq(), h.ts(), h.turnRole(), h.text(), h.meta(), h.score(), h.matched()))
                .toList(), o.degraded(), o.clusters().stream()
                .map(c -> new VerbatimSearchResponse.ClusterAttachResponse(c.cluster(), c.docs()))
                .toList());
    }

    /**
     * 时间序读面：读窗内最新 n 行、升序返回（会话回放序，注入面直用）。产品注入面
     * 不传 scope——读窗由服务端配置裁决；显式 scope 保留给 bench 选面，可整参关掉。
     */
    @GetMapping("/recent")
    public VerbatimSearchResponse recent(@RequestParam String context_id,
                                         @RequestParam(required = false) String scope,
                                         @RequestParam(required = false) Integer limit) {
        access.checkReadIfPresent(context_id);
        List<VerbatimSearchService.Hit> hits = verbatimSearch.recent(context_id, scope, limit);
        auditLog.insert("verbatim-read", null, context_id, null, null, !hits.isEmpty(), hits.size());
        return new VerbatimSearchResponse(hits.stream()
                .map(h -> new VerbatimSearchResponse.VerbatimHitResponse(h.vbId(), h.contextId(),
                        h.seq(), h.ts(), h.turnRole(), h.text(), h.meta(), null, null))
                .toList(), Set.of());
    }
}
