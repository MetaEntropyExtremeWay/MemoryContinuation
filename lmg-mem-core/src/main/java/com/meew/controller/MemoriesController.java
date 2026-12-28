package com.meew.controller;

import com.meew.service.AuditService;
import com.meew.dto.GetResponse;
import com.meew.dto.LoadContextResponse;
import com.meew.service.LifecycleService;
import com.meew.service.ReviewService;
import com.meew.dto.DomainNamesResponse;
import com.meew.dto.SearchResponse;
import com.meew.exception.BadRequestException;
import com.meew.exception.ConflictException;
import com.meew.exception.ForbiddenException;
import com.meew.exception.NotFoundException;
import com.meew.exception.ReviewRequiredException;
import com.meew.dto.DestroyRequest;
import com.meew.dto.DestroyResponse;
import com.meew.dto.DomainScrubResponse;
import com.meew.dto.DocSaveRequest;
import com.meew.dto.SkillSaveRequest;
import com.meew.dto.RecordingResponse;
import com.meew.service.FunctionService;
import com.meew.service.LoadContextService;
import com.meew.service.MemoryService;
import com.meew.service.SearchService;
import com.meew.spi.AccessPolicy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * /memories 端点：写路径（doc-save / skill-save 按类型分口、destroy 销毁）、
 * 混合检索 search 与读路径（load-context 沿
 * 链载入 / get 统一取回口——唯一取回端点，facet 钉出口面，value 只从 get 的 body 面出）。
 * 职责仅做 HTTP ↔ 领域层的参数搬运；
 * 校验、事务、派生字段、融合排序、频控在领域服务。命中强化（search /
 * get body 面命中 +δ）与审计留痕（全量：write / search /
 * load_context / destroy——检索记范围与数量不记原文）也在此编排——两者都是
 * 业务事务之外的副作用，经各自服务即时提交（强化走生命周期服务，审计走
 * audit 服务；拒绝路径的留痕不随业务回滚被吞）。
 */
@RestController
@RequestMapping("/memories")
public class MemoriesController {

    private final MemoryService memories;
    private final SearchService search;
    private final LoadContextService loadContext;
    private final FunctionService functions;
    private final LifecycleService lifecycle;
    private final ReviewService reviews;
    private final AuditService auditLog;
    private final AccessPolicy access;

    public MemoriesController(MemoryService memories, SearchService search,
                              LoadContextService loadContext, FunctionService functions,
                              LifecycleService lifecycle, ReviewService reviews, AuditService auditLog,
                              AccessPolicy access) {
        this.memories = memories;
        this.search = search;
        this.loadContext = loadContext;
        this.functions = functions;
        this.lifecycle = lifecycle;
        this.reviews = reviews;
        this.auditLog = auditLog;
        this.access = access;
    }

    /** 写事实（kind=is 在此钉死——事实与技能两条写入路径分离，REST 面不可能把技能体塞进 doc）。 */
    @PostMapping("/doc-save")
    public RecordingResponse docSave(@RequestBody DocSaveRequest req) {
        access.checkWriteIfPresent(req.context_id());
        MemoryService.RecordingResult r = memories.recording(
                req.context_id(), "is", req.name(), req.doc(), null, req.meta());
        auditLog.insert("write", r.memId(), req.context_id(), req.name(), "is", true, null);
        return new RecordingResponse(r.memId(), Map.of("version", r.version()));
    }

    /** 写技能体与资产（kind=defn|funcall|flow，缺省 defn）。 */
    @PostMapping("/skill-save")
    public RecordingResponse skillSave(@RequestBody SkillSaveRequest req) {
        access.checkWriteIfPresent(req.context_id());
        String kind = req.kind() == null ? "defn" : req.kind();
        MemoryService.RecordingResult r = memories.recording(
                req.context_id(), kind, req.name(), req.doc(), req.value(), req.meta());
        auditLog.insert("write", r.memId(), req.context_id(), req.name(), kind, true, null);
        return new RecordingResponse(r.memId(), Map.of("version", r.version()));
    }

    /**
     * 统一取回口（唯一取回端点），三轴正交——定位（mem_id 或 context_id+name，沿链
     * 就近遮蔽）× 校验（kind）× 取面（facet），三参互不越权。facet 缺省按实际 kind
     * 自动路由：is 出 doc 面（value 不出、不强化）；defn / funcall / flow 出 value
     * 原文（频控 + 按事件审计 + 取 body 即强化）。facet=body 与缺省同义（显式拼写；
     * is 行同样落 doc 面——is 的 body 面就是 doc，内容载体在 doc）；facet=doc =
     * 任意 kind 的 doc 面纯读（不强化不审计不限流——检索截断面的下钻取回与运行态
     * 探针）。kind 显式传时为校验器：与实际不符按未找到处理（message 带实际 kind
     * 自明修法），404 前落 miss 审计——「每次解析含 miss」的留痕契约；kind 在场的
     * 探测未找到同样留痕，kind 缺席的裸读未找到不审计（纯读口径）。定位单次：
     * item() 定位后 body 面按已定位 mem_id PK 取值（不沿链重走）。旧 facet=defn /
     * flow 派发闸已删：派发严格性归 kind 参数（内核派发面传 facet=body&kind=defn /
     * flow，非本 kind 404），facet 取值域 = doc / body。调用方无需预知 kind。
     */
    @GetMapping("/get")
    public GetResponse get(@RequestParam(required = false) String mem_id,
                           @RequestParam(required = false) String context_id,
                           @RequestParam(required = false) String name,
                           @RequestParam(required = false) String kind,
                           @RequestParam(required = false) String facet) {
        if (facet != null && !facet.isBlank()
                && !"doc".equals(facet) && !"body".equals(facet)) {
            throw new BadRequestException("facet must be one of doc/body (omitted = auto-route by kind)");
        }
        boolean typed = kind != null && !kind.isBlank();
        MemoryService.Item it;
        try {
            it = memories.item(mem_id, context_id, name);
        } catch (NotFoundException e) {
            if (typed) {
                functions.auditMiss(null, name, null); // typed 探测未找到 = 解析 miss（留痕契约）
            }
            throw e;
        }
        access.checkRead(it.contextId()); // 授权先于 kind 校验（越权不泄露「实际 kind」这类存在性信息）
        if (typed && !kind.equals(it.kind())) {
            functions.auditMiss(it.memId(), it.name(), it.kind()); // 校验拒也是解析 miss：404 前留痕
            throw new NotFoundException(
                    "no memory matches kind=" + kind + " (found kind=" + it.kind() + ")");
        }
        if ("doc".equals(facet) || "is".equals(it.kind())) {
            return docFace(it);
        }
        return bodyFace(it, functions.fetchBody(it.memId()));
    }

    /** doc 面出口：value 恒 null 不序列化，不强化不审计不限流（纯读）。 */
    private static GetResponse docFace(MemoryService.Item it) {
        return new GetResponse(it.memId(), it.contextId(), it.kind(), it.name(),
                it.doc(), null, it.status(), it.meta());
    }

    /** body 面出口：value 原文；取 body 即使用——频控与审计已在 fetchBody 收口，强化在此补记。
     *  meta 取 item 面（it 与 f 同行、推导同口径，item 面多注入 layer——/memory 下钻只读标记与 doc 面同源）。 */
    private GetResponse bodyFace(MemoryService.Item it, FunctionService.Fetched f) {
        lifecycle.reinforceBody(List.of(f.memId()));
        return new GetResponse(it.memId(), it.contextId(), it.kind(), it.name(),
                it.doc(), f.value(), it.status(), it.meta());
    }

    private static List<DomainScrubResponse> scrubResponses(List<MemoryService.DomainScrub> scrubs) {
        return scrubs.stream()
                .map(s -> new DomainScrubResponse(s.list_mem_id(), s.list_name(), s.action(), s.remaining()))
                .toList();
    }

    /** 域清单清账审计：forget 联动动的每份清单一行（独立事件名 domain-scrub——
     *  line-removed 时清单没销毁，记 destroy 会误导取证；hits=剥后剩余行数；
     *  与 destroy 审计同口径，业务事务外即时提交）。 */
    private void auditDomainScrubs(List<MemoryService.DomainScrub> scrubs) {
        for (MemoryService.DomainScrub s : scrubs) {
            auditLog.insert("domain-scrub", s.list_mem_id(), null, s.list_name(), "is", true, s.remaining());
        }
    }

    /** 销毁全程审计：成功与拒绝（治理 403 / 依赖 409）都留痕——审计在业务事务外即时提交，拒绝路径不被回滚吞。 */
    @PostMapping("/destroy")
    public DestroyResponse destroy(@RequestBody(required = false) DestroyRequest req) {
        access.checkWriteIfPresent(req == null ? null : req.context_id());
        try {
            MemoryService.DestroyResult r = memories.destroy(
                    req == null ? null : req.mem_id(),
                    req == null ? null : req.context_id(),
                    req == null ? null : req.name(),
                    req == null ? null : req.mode());
            auditLog.insert("destroy", r.memId(), req == null ? null : req.context_id(),
                    null, null, true, null);
            auditDomainScrubs(r.domain_scrubs());
            return new DestroyResponse(r.memId(), r.status(), r.dependents(), scrubResponses(r.domain_scrubs()));
        } catch (ReviewRequiredException e) {
            // REVIEW 裁决：入人工审核队列后仍以 403 回（「未批准 = 不动作」）；
            // 入队与审计在业务事务回滚之后即时提交，不随回滚被吞
            long reviewId = reviews.enqueue(e.memId(), "forget");
            auditLog.insert("destroy", e.memId(), req == null ? null : req.context_id(),
                    null, null, false, null);
            throw new ReviewRequiredException("forget requires manual review (queued #" + reviewId + ")", e.memId());
        } catch (ForbiddenException | ConflictException e) {
            auditLog.insert("destroy", req == null ? null : req.mem_id(),
                    req == null ? null : req.context_id(), null, null, false, null);
            throw e;
        }
    }

    /**
     * q 可重复传（?q=a&q=b，多组同义 query）；单值含逗号会被 Spring 按逗号拆分。审计记范围与数量、不记 q 原文。
     * reinforce=false 跳过命中强化（评测/诊断例外）：不改变库状态的读路径——
     * 同库多轮对照（如基准 topk 扫描）不互相污染排序；缺省 true 与真实消费方行为一致。
     * min_score 覆盖本次请求的准入门槛（同属评测/诊断例外，[0,1]）：缺省用服务配置；
     * 归因探针传 0 = 拿门槛前候选（命中行常态即带 evidence/matched 准入面读数，
     * 门槛复算随时可做）——只动门槛，召回路 / 排序 / 强化不受影响。
     */
    @GetMapping("/search")
    public SearchResponse search(@RequestParam List<String> q,
                                 @RequestParam String context_id,
                                 @RequestParam(required = false) String kind,
                                 @RequestParam(required = false) Integer topk,
                                 @RequestParam(required = false, defaultValue = "true") boolean reinforce,
                                 @RequestParam(required = false) Double min_score,
                                 @RequestParam(required = false) Integer domains) {
        access.checkReadIfPresent(context_id);
        SearchService.Outcome o = search.search(q, context_id, kind, topk, min_score, domains);
        List<SearchService.Hit> hits = o.hits();
        if (reinforce) {
            lifecycle.reinforceSearch(hits.stream().map(SearchService.Hit::memId).toList()); // 查询命中 +δ（中档）
        }
        auditLog.insert("search", null, context_id, null, kind, !hits.isEmpty(), hits.size());
        // 附带块是呈现层：reinforce 只吃 hits（附带条目不强化）、审计口径不含附带。
        // search 恒带 domains 字段（[] = 无可附或未开；null 只属 load-context 等非 query 读路径）。
        return new SearchResponse(hits.stream()
                .map(h -> new SearchResponse.SearchHitResponse(
                        h.memId(), h.name(), h.kind(), h.doc(), h.meta(), h.evidence(), h.matched(), h.sig()))
                .toList(), o.degraded(), o.domains().stream()
                        .map(d -> new SearchResponse.DomainAttachResponse(d.domain(), d.items()))
                        .toList());
    }

    /**
     * 域名全集（直查零检索，字典序）：沿链取全部现有域名（active、未替代、不含域清单
     * 遗留行）。消费面 = 晋升评估提示词的「现有域名清单」——同主题沿用既有名（聚合
     * 锚点全等语义的命名收敛）。无 q 语义、不触发命中强化。
     */
    @GetMapping("/domains")
    public DomainNamesResponse domains(@RequestParam String context_id) {
        access.checkReadIfPresent(context_id);
        List<String> names = search.listDomainNames(context_id);
        auditLog.insert("domains", null, context_id, null, null, !names.isEmpty(), names.size());
        return new DomainNamesResponse(names);
    }

    /**
     * 沿链载入（无 query，按 activation × 新鲜度）——会话恢复 / 预注入。
     * 双区响应：results 资源面（= 注入面「近期活跃」区，客户端 topk）+ ambient
     * 恒注入区（is@非 session 层）；ambient-topk 缺省走服务端配置、请求可选覆盖
     * （0 = 区关）。ambient 入选行走注入档强化（弱档 +δ、冷却窗内幂等、不 bump
     * updated_at——被注入非被使用）；results 不强化（预注入是被动供给而非使用
     * 信号）。审计口径 = 两区注入总量。
     */
    @GetMapping("/load-context")
    public LoadContextResponse loadContext(@RequestParam String context_id,
                                           @RequestParam(required = false) Integer topk,
                                           @RequestParam(required = false) Integer ambient_topk) {
        access.checkReadIfPresent(context_id);
        LoadContextService.Outcome o = loadContext.load(context_id, topk, ambient_topk);
        lifecycle.reinforceAmbient(o.ambient().stream().map(SearchService.Hit::memId).toList());
        int injected = o.results().size() + o.ambient().size();
        auditLog.insert("load_context", null, context_id, null, null, injected > 0, injected);
        return new LoadContextResponse(
                o.results().stream()
                        .map(h -> new SearchResponse.SearchHitResponse(
                                h.memId(), h.name(), h.kind(), h.doc(), h.meta(), null, null, h.sig()))
                        .toList(),
                o.ambient().stream()
                        .map(h -> new SearchResponse.SearchHitResponse(
                                h.memId(), h.name(), h.kind(), h.doc(), h.meta(), null, null, h.sig()))
                        .toList());
    }

}
