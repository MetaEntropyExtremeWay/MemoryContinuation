package com.meew.service.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.exception.BadRequestException;
import com.meew.exception.ConflictException;
import com.meew.exception.ForbiddenException;
import com.meew.exception.NotFoundException;
import com.meew.exception.ReviewRequiredException;
import com.meew.repository.ContextRepository;
import com.meew.repository.MemoryRepository;
import com.meew.repository.OutboxRepository;
import com.meew.service.AuditService;
import com.meew.service.ScheduleService;
import com.meew.service.policy.LifecyclePolicy;
import com.meew.service.policy.MemView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 记忆写入面：recording（插入 / 按名 upsert + Outbox 同事务）、批量 upsert、销毁与审批销毁。
 *
 * 只做写编排与事务边界；查询归 MemoryQueryService，meta / flow 规则归策略类。
 * 门面 MemoryService 保留既有 API record，负责映射，controller 不感知本类。
 */
@Service
public class MemoryWriteService {

    private static final Set<String> KINDS = MemoryKinds.KINDS;
    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};
    private static final Logger log = LoggerFactory.getLogger(MemoryWriteService.class);

    private final ContextRepository contexts;
    private final MemoryRepository mems;
    private final OutboxRepository outbox;
    private final ObjectMapper json;
    private final LifecyclePolicy policy;
    private final ScheduleService schedule;
    private final AuditService auditLog;

    public MemoryWriteService(ContextRepository contexts, MemoryRepository mems, OutboxRepository outbox,
                              ObjectMapper json, LifecyclePolicy policy, ScheduleService schedule,
                              AuditService auditLog) {
        this.contexts = contexts;
        this.mems = mems;
        this.outbox = outbox;
        this.json = json;
        this.policy = policy;
        this.schedule = schedule;
        this.auditLog = auditLog;
    }

    public record WriteResult(String memId, int version) {}

    @Transactional
    public WriteResult recording(String contextId, String kind, String name, String doc,
                                 String value, Map<String, Object> meta) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if (kind == null || !KINDS.contains(kind)) {
            throw new BadRequestException("kind must be one of is/defn/funcall/flow");
        }
        boolean named = name != null && !name.isBlank();
        if (("defn".equals(kind) || "funcall".equals(kind) || "flow".equals(kind)) && !named) {
            throw new BadRequestException("kind " + kind + " requires a name");
        }
        // defn 必须有 value 的约束只在新建分支生效：upsert 不带 value = 保留旧 body
        boolean hasValue = value != null && !value.isBlank();
        if (!contexts.exists(contextId)) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }

        String memId = null;
        Integer existingVersion = null;
        if (named) {
            MemoryRepository.ActiveName an = mems.findActiveByName(contextId, name);
            if (an != null) {
                // 名字在 context 内跨 kind 唯一，而 upsert 从不改 kind——跨 kind 同名落条是
                // 静默语义破坏（is 条目顶着任务名收下 schedule 键，任务面 value 读不回；
                // 反向 defn 落 is 行同理），在名字所有权的单源处显式拒绝。
                // 前置于 version CAS：跨 kind 冲突不是并发冲突，不该以 409 重试语义呈现。
                if (!kind.equals(an.kind())) {
                    throw new BadRequestException("name '" + name + "' already belongs to a kind="
                            + an.kind() + " memory; names are unique across kinds - "
                            + "use a different name or destroy the existing memory first");
                }
                memId = an.memId();
                existingVersion = an.version();
            }
        }

        long now = System.currentTimeMillis();
        if (existingVersion == null) {
            if ("defn".equals(kind) && !hasValue) {
                throw new BadRequestException("defn requires a value body");
            }
            if ("flow".equals(kind)) {
                // flow 带 schedule 键不在此显式拦：ScheduleService.validateDefinition 的
                // kind=funcall 守卫即互斥闸（flow 是纯资产，任务借宿 funcall）
                if (!hasValue) {
                    throw new BadRequestException("flow requires a value body (parameterized flow DSL)");
                }
                if (doc == null || doc.isBlank()) {
                    // 检索资产：目录行唯一文本面是 doc（一句话主旨），空则目录行无意义
                    throw new BadRequestException("flow requires a non-empty doc (catalog purpose line)");
                }
            }
            // 定时任务面：schedule 键在场 → 校验 + 整形（status=armed 注入、next_fire 随写带入、
            // 其余运行时键剥离）；非任务 shaped 为 null 原样走
            Map<String, Object> shaped = schedule.prepareCreate(contextId, kind, value, meta);
            Map<String, Object> m = strippedMeta(shaped == null ? meta : shaped);
            MemoryMetaPolicy.applyApproval(meta, m); // 显式提交面：approved=true → activation 高起步（服务端规则）
            if ("flow".equals(kind)) {
                FlowAssetPolicy.applyInitialFields(m, name, value, doc, now);
            }
            String metaJson = toJson(m);
            memId = UUID.randomUUID().toString();
            try {
                mems.insert(memId, contextId, kind, named ? name : null,
                        doc == null ? "" : doc, hasValue ? value : "", metaJson, now);
            } catch (DuplicateKeyException e) {
                // 并发下同名插入竞态（lookup 与 INSERT 之间另一请求先落）
                throw new ConflictException("concurrent insert of the same name; retry the upsert", null);
            }
            outbox.enqueue(memId, "index", now);
            if (shaped != null) {
                schedule.maintainEdges(memId, contextId, value); // 调用态引用登记依赖边（同事务）
            }
            log.info("recording insert mem_id={} ctx={} kind={} name={}", memId, contextId, kind, name);
            return new WriteResult(memId, 1);
        }

        // ---- upsert：乐观锁可选（version 经 meta.version 传入，接口不设独立字段）。
        // 不传 = last-write-wins 盲写（简单写入方零预检零重试）；显式传且不符 = 409
        // （要防丢失更新的调用方——如固化路径——自带版本比对）
        Integer providedVersion = MemoryMetaPolicy.number(MemoryMetaPolicy.value(meta, "version"));
        if (providedVersion != null && providedVersion != existingVersion) {
            throw new ConflictException(
                    "version conflict: send meta.version=" + existingVersion + " to update this memory", null);
        }

        // 旧行一次取全。upsert 的保留语义统一为「缺省即不动，显式提交才覆盖」：
        // value 不带保留旧 body、doc 不带保留旧 doc（曾清成 ""，与 value 不对称）、
        // meta 合并——旧 meta（剥 managed key）打底、本次提交的 key 覆盖，
        // 未提交的 links / keywords / trust 等不再被无心抹掉（links 被抹 = destroy 依赖拦截静默失效）。
        // 合并的代价：客户端无法显式「删」某个 meta key（只能覆盖值）——防意外丢失优先。
        Map<String, Object> row = mems.fetchForUpsert(memId);
        String finalValue = hasValue ? value : (String) row.get("value");
        String finalDoc = doc != null ? doc : (String) row.get("doc");

        // 定时任务面（update）：按生效 value 校验（不带 value = 沿用旧任务体）+ 运行时键剥离——
        // 提交面的 next_fire / events / 租约 / 统计被剥、库内现值经下方合并自然保留（调度核独占）；
        // 非任务 submission 为 null 原样走
        Map<String, Object> shaped = schedule.prepareUpdate(contextId, kind, finalValue, meta);
        Map<String, Object> submission = shaped == null ? meta : shaped;

        Map<String, Object> oldMeta = fromJson((String) row.get("meta_json"));
        for (String managed : MemoryMetaPolicy.managedKeys()) {
            oldMeta.remove(managed);
        }
        Map<String, Object> metaOut = new LinkedHashMap<>(oldMeta);
        metaOut.putAll(strippedMeta(submission)); // 提交覆盖（sig 是普通 meta：传了直通、不传沿用旧值）
        MemoryMetaPolicy.applyApproval(meta, metaOut); // 显式提交面：approved=true → activation 高起步（重复提交幂等：再置 1.0 无害）
        if ("flow".equals(kind)) {
            // 槽位与签名按生效 value/doc 重算；生命周期计数沿库内旧值（老 meta 合并自然保留）。
            // 漂移（签名变了）→ streak 清零：实现变了旧统计作废。审计行进本事务是刻意的——
            // 漂移描述的就是这次写入，回滚 = 没写 = 无漂移（与 miss 审计防回滚吞的口径不冲突）。
            List<String> slots = FlowAssetPolicy.extractInputSlots(finalValue);
            String sig = FlowAssetPolicy.signature(name, slots, finalDoc);
            Object oldSig = oldMeta.get("signature_hash");
            metaOut.put("slots", slots);
            metaOut.put("signature_hash", sig);
            if (oldSig != null && !oldSig.equals(sig)) {
                metaOut.put("success_streak", 0);
                auditLog.insert("flow_signature_drift", memId, contextId, name, "flow", true, null);
                log.info("flow signature drift mem_id={} name={} old={} new={}", memId, name, oldSig, sig);
            }
        }
        if (hasValue) {
            // 修正重置（可观测口径）：带 value 的修正显式写回清零。任何 upsert 本就是新
            // revision——上方 managed 剥离已使 failed_count / deprecated 不跨 upsert 保留
            // （缺省读侧同 false），显式 false 只是让 item 响应自解释。
            metaOut.put("failed_count", 0);
            metaOut.put("deprecated", false);
        }
        String metaJson = toJson(metaOut);
        int updated = mems.updateVersioned(memId, finalDoc, finalValue, metaJson, providedVersion, now);
        if (updated == 0) {
            throw new ConflictException("version conflict (concurrent write)", null);
        }
        outbox.enqueue(memId, "index", now);
        if (shaped != null) {
            schedule.maintainEdges(memId, contextId, finalValue); // 引用可能已换：先全清再按现值登记（同事务）
        }
        log.info("recording upsert mem_id={} ctx={} kind={} name={} version={}",
                memId, contextId, kind, name, existingVersion + 1);
        return new WriteResult(memId, existingVersion + 1);
    }

    /** 客户端 meta 剥离服务端管理字段（策略见 MemoryMetaPolicy；这里保留告警接线）。 */
    private static Map<String, Object> strippedMeta(Map<String, Object> meta) {
        return MemoryMetaPolicy.stripManaged(meta, managed ->
                log.warn("client meta passthrough of managed key '{}' stripped (server-managed; approval goes via meta.approved)", managed));
    }

    public record DestroyResult(String memId, String status, List<String> dependents,
                                List<DomainScrub> domain_scrubs) {}

    /** 域清单清账结果：action = line-removed（剥行，清单存续）/ list-destroyed（成员剥空，清单一并销毁）。 */
    public record DomainScrub(String list_mem_id, String list_name, String action, int remaining) {}

    /**
     * 销毁：定位 → 写权裁决 → 治理钩子 → 执行，同一事务。
     *
     * <p>定位：带 mem_id 按 id 取行；否则从 context_id 起沿祖先逐层找该名字的活跃行（不含 /root）。
     * 写权裁决打在<b>命中行所在的 context</b> 上（{@code authorizeWrite}），不看请求里的 context_id：
     * 按 id 定位的请求不一定带 context_id，按名定位的行可能在祖先层——只看请求里的 context_id，
     * 「带一个自己可写的 context_id + 别处的 mem_id」或「从会话上溯到 project 层的同名行」就越过了
     * 授权。具体策略由调用方递入（本服务不认识策略实现，单机版与托管形态走同一份写路径）。
     */
    @Transactional
    public DestroyResult destroy(String memId, String contextId, String name, String mode,
                                 Consumer<String> authorizeWrite) {
        List<Map<String, Object>> rows;
        if (memId != null && !memId.isBlank()) {
            rows = mems.governanceRowById(memId);
        } else if (contextId != null && !contextId.isBlank() && name != null && !name.isBlank()) {
            // 同名多行（active + tombstone）取活着的那个：销毁按名作用于当前活跃行。
            // 查链深度由服务端定：客户端只报自己的 context_id，这里沿祖先上溯到管理上限——
            // 谁能销毁哪层是服务端权限面（多用户服务端按用户凭证分级：能管 session 只查
            // session、能管 project 查到 project），客户端不自定权限边界。
            // 仅墓碑的 hop 不停步：晋升退役让「浅层墓碑（session 源行）+ 深层活行（上层克隆）」
            // 成为常态，停在墓碑会幂等假成功、活行永远够不着——记下墓碑（留最浅那条：最贴近
            // 请求 context、与首次 forget 命中的行一致）继续上溯，命中活行才算找到；全链无活行
            // 但见过墓碑 → 幂等成功（按名 forget 二次调用语义不变）。
            rows = new ArrayList<>();
            List<Map<String, Object>> seenTombstone = null;
            boolean foundActive = false;
            for (String hop : destroyHops(contextId)) {
                List<Map<String, Object>> hit = mems.governanceRowByName(hop, name);
                if (hit.isEmpty()) continue;
                if ("active".equals(hit.get(0).get("status"))) { rows = hit; foundActive = true; break; }
                if (seenTombstone == null) seenTombstone = hit;
            }
            if (!foundActive) {
                // root 全局层是 admin 面：agent 链（session→project）够不着它——名字只活在
                // /root 的活行既不是「未找到」也不是「已销毁」，明确 403 给用户实底
                // （/root 不进 destroyHops：此处只做守卫判定，agent 路径绝不销毁 root 行；
                // admin 侧走 destroyApproved / by-id，不受本守卫影响）。
                List<Map<String, Object>> rootHit = mems.governanceRowByName("/root", name);
                if (!rootHit.isEmpty() && "active".equals(rootHit.get(0).get("status"))) {
                    throw new ForbiddenException("root layer memory is admin-only; use admin console");
                }
                if (seenTombstone != null) rows = seenTombstone; // 幂等：已死，无活行
                else if (!rootHit.isEmpty()) rows = rootHit; // root 只剩墓碑：同链上墓碑的幂等口径（曾销毁过 → 回 destroyed，不 404）
            }
        } else {
            throw new BadRequestException("destroy requires mem_id, or context_id + name");
        }
        if (rows.isEmpty()) {
            throw new NotFoundException("memory not found");
        }
        Map<String, Object> row = rows.get(0);
        String id = (String) row.get("mem_id");
        authorizeWrite.accept((String) row.get("context_id"));
        String status = (String) row.get("status");
        if ("destroyed".equals(status)) {
            return new DestroyResult(id, "destroyed", List.of(), List.of()); // 幂等：已销毁直接回成功（本次无清单动作）
        }

        // 治理钩子：DENY → 403 outright；REVIEW → 403 + api 层入人工审核队列
        Map<String, Object> memMeta = fromJson((String) row.get("meta_json"));
        LifecyclePolicy.Decision d = policy.decideForget(new MemView(
                id, (String) row.get("context_id"), (String) row.get("kind"), (String) row.get("name"),
                (String) row.get("layer"),
                memMeta.get("activation") instanceof Number a ? a.doubleValue() : 0.6, memMeta));
        if (d == LifecyclePolicy.Decision.REVIEW) {
            log.info("destroy {} -> policy REVIEW (manual review queue)", id);
            throw new ReviewRequiredException("forget requires manual review (policy REVIEW)", id);
        }
        if (d != LifecyclePolicy.Decision.ALLOW) {
            log.info("destroy {} -> policy DENY", id);
            throw new ForbiddenException("forget denied by lifecycle policy");
        }
        return doDestroy(id, mode, row);
    }

    /**
     * 人工审核批准后的销毁（api/ReviewsController 编排调用）：跳过 decideForget——
     * 批准即治理结果；依赖反查仍生效（mode=force 可越），治理不被审批自动放大。
     */
    @Transactional
    public DestroyResult destroyApproved(String memId, String mode) {
        List<Map<String, Object>> rows = mems.governanceRowById(memId);
        if (rows.isEmpty()) {
            throw new NotFoundException("memory not found");
        }
        String id = (String) rows.get(0).get("mem_id");
        if ("destroyed".equals(rows.get(0).get("status"))) {
            return new DestroyResult(id, "destroyed", List.of(), List.of()); // 幂等
        }
        return doDestroy(id, mode, rows.get(0));
    }

    private DestroyResult doDestroy(String id, String mode, Map<String, Object> row) {
        // 依赖反查：与 /memories/links 反向边同口径（active 全库反查）
        List<String> dependents = mems.dependentIds(id);
        if (!dependents.isEmpty() && !"force".equals(mode)) {
            throw new ConflictException("memory has dependents (mode=force to destroy anyway)", dependents);
        }

        long now = System.currentTimeMillis();
        mems.markDestroyed(id, now);
        schedule.onTaskDestroyed(id); // 任务条目：依赖边摘除 + 执行历史清行（同事务；非任务无操作）
        outbox.deleteVector(id); // 状态翻转不触发 FK 级联，显式删
        outbox.enqueue(id, "delete", now);
        List<DomainScrub> scrubs = scrubDomainLists((String) row.get("context_id"),
                (String) row.get("name"), fromJson((String) row.get("meta_json")), now);
        log.info("destroy mem_id={} mode={} dependents={} domain_scrubs={}",
                id, mode, dependents.size(), scrubs.size());
        return new DestroyResult(id, "destroyed", dependents, scrubs);
    }

    /**
     * 域清单清账（forget 联动，同事务）：清单是晋升收尾落盘的文本快照（头行
     * 「名（域清单 N 项）」+ 成员行「- 成员名：一句话」），成员销毁不剥行则快照行
     * 永久残留（/memory 仍列已销毁条目）。行匹配「- <名>：」全角冒号定界（名精确
     * 到边界，sy-in 不误伤 sy-in2）；剥后仍有成员行 → doc 重写 + 头行计数重算 +
     * 检索索引刷新；剥空 → 清单条目一并销毁（与 doDestroy 同三步；空清单无聚合
     * 价值，与生成侧「无行不写」同口径，重新晋升会写新清单）。
     * 不触发：无名行（facts / 清单本身没有可剥的行）、清单条目自身（domain-summary
     * 不自剥）、其他层的清单（只扫被销毁行的 context——清单与成员同锚点层，浅层
     * 有重名活行时其清单行本就该保留）。
     */
    private List<DomainScrub> scrubDomainLists(String contextId, String name,
                                               Map<String, Object> memMeta, long now) {
        if (name == null || name.isBlank() || "domain-summary".equals(memMeta.get("cognitive"))) {
            return List.of();
        }
        List<DomainScrub> scrubs = new ArrayList<>();
        for (Map<String, Object> list : mems.domainListRows(contextId)) {
            String listId = (String) list.get("mem_id");
            String listName = (String) list.get("name");
            String doc = (String) list.get("doc");
            if (listId == null || doc == null) continue;
            String prefix = "- " + name + "：";
            List<String> kept = new ArrayList<>();
            boolean touched = false;
            for (String line : doc.split("\n", -1)) {
                if (line.startsWith(prefix)) touched = true;
                else kept.add(line);
            }
            if (!touched) continue;
            long members = kept.stream().filter(l -> l.startsWith("- ")).count();
            if (members == 0) {
                mems.markDestroyed(listId, now);
                outbox.deleteVector(listId);
                outbox.enqueue(listId, "delete", now);
                scrubs.add(new DomainScrub(listId, listName, "list-destroyed", 0));
            } else {
                String header = kept.get(0);
                if (header.contains("（域清单") && header.endsWith("）")) {
                    kept.set(0, listName + "（域清单 " + members + " 项）");
                }
                mems.updateDoc(listId, String.join("\n", kept), now);
                outbox.enqueue(listId, "index", now); // doc 变了，检索面跟上
                scrubs.add(new DomainScrub(listId, listName, "line-removed", (int) members));
            }
        }
        return scrubs;
    }

    /** 按名销毁的查找链：请求 context 起沿祖先上溯至单段根为止（不含 /root 本身）。 */
    private static List<String> destroyHops(String contextId) {
        List<String> hops = new ArrayList<>();
        String cur = contextId;
        while (cur != null && cur.startsWith("/") && !cur.equals("/root")) {
            hops.add(cur);
            int cut = cur.lastIndexOf('/');
            cur = cut <= 0 ? null : cur.substring(0, cut);
        }
        return hops;
    }

    public record UpsertOp(String contextId, String kind, String name, String doc,
                           String value, Map<String, Object> meta) {}

    /** 批内 upsert 失败：携带失败 op 下标（api 层据此逐条标结果；异常穿出事务代理即整段回滚）。 */
    public static class UpsertFailedException extends RuntimeException {
        public final int index;

        public UpsertFailedException(int index, RuntimeException cause) {
            super("batch upsert #" + index + " failed: " + cause.getMessage(), cause);
            this.index = index;
        }
    }

    /**
     * 批量写 upsert 段：单事务原子执行——批量重定向引用（泛化合并改写
     * links）半途失败即悬空引用，须整段回滚。逐 op 复用单条 recording 的校验与
     * upsert 语义（类内自调用不经代理，但外层事务边界已覆盖：repository 调用参与
     * 本方法事务）。destroy 段不在此：治理钩子逐条裁决（REVIEW/403）是逐条语义，
     * 编排在 api 层逐条走单条 destroy（各自独立事务）。
     */
    @Transactional
    public List<WriteResult> batchUpserts(List<UpsertOp> ops) {
        List<WriteResult> results = new ArrayList<>(ops.size());
        for (int i = 0; i < ops.size(); i++) {
            UpsertOp op = ops.get(i);
            try {
                results.add(recording(op.contextId(), op.kind(), op.name(), op.doc(),
                        op.value(), op.meta()));
            } catch (BadRequestException | ConflictException e) {
                throw new UpsertFailedException(i, e);
            }
        }
        return results;
    }

    private String toJson(Map<String, Object> m) {
        try {
            return json.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new BadRequestException("meta is not serializable: " + e.getOriginalMessage());
        }
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
