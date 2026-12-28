package com.meew.service;

import com.meew.config.LifecycleProperties;

import com.meew.repository.ContextRepository;
import com.meew.repository.LifecycleRepository;
import com.meew.repository.MemoryRepository;
import com.meew.repository.OutboxRepository;
import com.meew.service.policy.LifecyclePolicy;
import com.meew.service.policy.MemView;
import com.meew.service.policy.PolicyParams;
import com.meew.exception.BadRequestException;
import com.meew.exception.NotFoundException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 生命周期域核心：activation 用进废退闭环。
 *
 * <ul>
 *   <li><b>强化</b>（按信号强度分档）：查询命中 {@link #reinforceSearch}（中档）/
 *       body 取用 {@link #reinforceBody}（强档）+δ 封顶 1.0，同时 bump updated_at
 *       （freshness = 最后使用语义）；不 bump version——机械触碰非内容更新，乐观锁
 *       不受扰。恒注入区注入 {@link #reinforceAmbient}（弱档）不 bump updated_at
 *       （被注入非被使用，冷却窗内幂等）。</li>
 *   <li><b>衰减 + GC</b>（{@link #sweep}，DecayWorker 轮询 / 测试直调）：按 layer
 *       增量衰减（基准 GREATEST(last_decay_ms, updated_at)，防重复按全 Δt 复合衰减；
 *       强化 bump updated_at → 基准前移 → 用过的少衰减）；跌破 gc-threshold 的
 *       候选过依赖反查与 {@link LifecyclePolicy#decideExpunge} 后销毁（与
 *       MemoryService.destroy 同三步，SQL 已收敛进 repository，两路共用不漂移）；
 *       flow 资产不走阈值管线——candidate 超 TTL 走同款销毁流程（判据换
 *       last_verified_at，stable / deprecated 永不自动销毁）。</li>
 *   <li><b>失败上报</b>（{@link #reportFailure}）：failed_count 累加，达
 *       max-failed-count 标记 deprecated（读侧降权与标注见 search 域；
 *       upsert 带 value 修正即重置，见 MemoryService）。</li>
 *   <li><b>显式过时</b>（{@link #deprecate}）：全 kind 直接置 deprecated（晋升
 *       合并退役被吸收旧条 / 事实已知失效）；可逆（upsert 修正重置）、幂等、逐条审计。</li>
 *   <li><b>晋升</b>（{@link #promotionScan} / {@link #promote}）：会话收尾流——
 *       scan 报 session 层超阈值候选，promote 逐条克隆至上层（缺省 /root/main），
 *       activation 重置、meta.promoted_from 溯源、同名幂等跳过；治理钩子
 *       decidePromotion 的 REVIEW 裁决入人工审核队列（reason='promotion'，
 *       批复编排见 api/ReviewsController）。{@link #markEvaluated} 给 session 打
 *       「已评估」标（session_eval 表），崩溃接力据此判重。</li>
 * </ul>
 *
 * 衰减范围：按生效参数（层缺省 + (layer,kind) 覆盖矩阵）逐格驱动——exempt 格
 * 不衰减不 GC（root 整层 = 管理员治理面；结构性永存例外走 kinds 覆盖），其余
 * is/defn/funcall 全参与用进废退；flow 不衰减（资产的 activation 是展示位，
 * 生命周期走自有键组 flow_status / last_verified_at）。expunge 的 REVIEW 裁决按
 * 「未批准 = 不动作」跳过并留 WARN（GC 批量不逐条入队；promotion 的 REVIEW
 * 已接人工审核队列）。
 */
@Service
public class LifecycleService {

    private static final Logger log = LoggerFactory.getLogger(LifecycleService.class);

    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};

    private final LifecycleRepository lifecycle;
    private final MemoryRepository mems;
    private final OutboxRepository outbox;
    private final ContextRepository contexts;
    private final ObjectMapper json;
    private final LifecyclePolicy policy;
    private final LifecycleProperties cfg;
    private final TransactionTemplate tx;
    private final ReviewService reviews;
    private final ScheduleService schedule;

    public LifecycleService(LifecycleRepository lifecycle, MemoryRepository mems, OutboxRepository outbox,
                            ContextRepository contexts, ObjectMapper json, LifecyclePolicy policy,
                            LifecycleProperties cfg, TransactionTemplate tx, ReviewService reviews,
                            ScheduleService schedule) {
        this.lifecycle = lifecycle;
        this.mems = mems;
        this.outbox = outbox;
        this.contexts = contexts;
        this.json = json;
        this.policy = policy;
        this.cfg = cfg;
        this.tx = tx;
        this.reviews = reviews;
        this.schedule = schedule;
    }

    // ---------------------------------------------------------------- 强化（按信号强度分档）

    /** 参与衰减遗忘的 kind（flow 走自有键组，不进此面）。 */
    private static final List<String> DECAY_KINDS = List.of("is", "defn", "funcall");

    /** 查询命中强化（中档，缺省 0.05）：search 命中 +δ 封顶 1.0，bump updated_at
     *  （freshness = 最后使用语义）；active 行限定。 */
    public void reinforceSearch(Collection<String> memIds) {
        doReinforce(memIds, cfg.reinforceDelta());
    }

    /** body 取用强化（强档，缺省 0.10）：/memories/get body 面取 value 即执行，
     *  信号强于查询命中。 */
    public void reinforceBody(Collection<String> memIds) {
        doReinforce(memIds, cfg.bodyReinforceDelta());
    }

    private void doReinforce(Collection<String> memIds, double delta) {
        if (memIds == null || memIds.isEmpty()) {
            return;
        }
        lifecycle.reinforce(memIds, 0.6, delta, System.currentTimeMillis());
    }

    /** 恒注入区注入强化（弱档，缺省 0.002）：被注入非被使用。冷却窗内幂等（SQL
     *  行级过滤 meta.last_ambient_ms，三消费口被同一冷却覆盖）、不 bump updated_at
     *  （防注入条目伪装「近期活跃」）。成员 = load-context 恒注入区入选行。 */
    public void reinforceAmbient(Collection<String> memIds) {
        if (memIds == null || memIds.isEmpty()) {
            return;
        }
        lifecycle.reinforceAmbient(memIds, 0.6, cfg.injectReinforceDelta(),
                cfg.ambientReinforceCooldownMs(), System.currentTimeMillis());
    }

    // ---------------------------------------------------------------- 失败上报

    public record FailureResult(String memId, int failedCount, boolean deprecated) {}

    public FailureResult reportFailure(String memId, String contextId, String name) {
        List<Map<String, Object>> rows;
        if (memId != null && !memId.isBlank()) {
            rows = lifecycle.failureRowById(memId);
        } else if (contextId != null && !contextId.isBlank() && name != null && !name.isBlank()) {
            rows = lifecycle.failureRowByName(contextId, name);
        } else {
            throw new BadRequestException("failure requires mem_id, or context_id + name");
        }
        if (rows.isEmpty()) {
            throw new NotFoundException("memory not found");
        }
        Map<String, Object> r = rows.get(0);
        String kind = (String) r.get("kind");
        if ("is".equals(kind)) {
            throw new BadRequestException("kind is has no failure semantics");
        }
        Map<String, Object> meta = fromJson((String) r.get("meta_json"));
        int failed = (meta.get("failed_count") instanceof Number n ? n.intValue() : 0) + 1;
        PolicyParams p = policy.params((String) r.get("layer")).forKind(kind);
        boolean deprecated = truthy(meta.get("deprecated")) || failed >= p.maxFailedCount();
        String id = (String) r.get("mem_id");
        lifecycle.updateFailureFlags(id, failed, deprecated);
        return new FailureResult(id, failed, deprecated);
    }

    // ---------------------------------------------------------------- 衰减 + GC

    /** 一轮 sweep：逐 (layer,kind) 衰减 + 阈值 GC + flow candidate TTL GC + 任务 deadline
     *  收尸；返回本轮销毁行数（失败只跳过不中断）。exempt 格整段跳过（不衰减不 GC）。 */
    public int sweep() {
        int expunged = 0;
        List<String> layers = lifecycle.activeLayers();
        for (String layer : layers) {
            PolicyParams layerParams = policy.params(layer);
            long now = System.currentTimeMillis();
            for (String kind : DECAY_KINDS) {
                PolicyParams p = layerParams.forKind(kind);
                if (p.exempt()) {
                    continue;
                }
                lifecycle.decayLayer(layer, kind, 0.6, now, p.decayDays());
            }
            expunged += expungeLayer(layer, layerParams);
        }
        expunged += expungeStaleFlows();
        expunged += reapExpiredTasks();
        log.info("sweep layers={} expunged={}", layers, expunged);
        return expunged;
    }

    /** 任务 deadline 到期收尸：无条件（含 armed）、不问治理钩子——deadline 是任务条目的
     *  显式死亡通道（区别于衰减 GC 的策略裁决）；销毁三步与依赖边 / 执行历史清理同事务。 */
    private int reapExpiredTasks() {
        List<Map<String, Object>> expired = lifecycle.expiredTaskRows(System.currentTimeMillis());
        for (Map<String, Object> r : expired) {
            String id = (String) r.get("mem_id");
            tx.executeWithoutResult(s -> {
                destroyForGc(id);
                schedule.onTaskDestroyed(id);
            });
            log.info("sweep reaped expired task {} (deadline, name={})", id, r.get("name"));
        }
        return expired.size();
    }

    private int expungeLayer(String layer, PolicyParams layerParams) {
        int n = 0;
        for (String kind : DECAY_KINDS) {
            PolicyParams p = layerParams.forKind(kind);
            if (p.exempt()) {
                continue;
            }
            for (Map<String, Object> r : lifecycle.expungeCandidates(layer, kind, 0.6, p.gcThreshold())) {
                if (tryExpunge(r)) {
                    n++;
                }
            }
        }
        return n;
    }

    /** flow 资产 TTL 管线：candidate 态且 last_verified_at 超过 TTL 的行进普通销毁流程
     *  （依赖反查 + 治理裁决 + 三步销毁——流程复用，候选判据换 TTL）；stable /
     *  deprecated 不自动销毁。root 层 exempt 永不自动 GC（decideExpunge 裁决）。 */
    private int expungeStaleFlows() {
        long cutoff = System.currentTimeMillis() - cfg.flowCandidateTtlMs();
        int n = 0;
        for (Map<String, Object> r : lifecycle.flowExpungeCandidates(cutoff)) {
            if (tryExpunge(r)) {
                n++;
            }
        }
        return n;
    }

    /** 单候选销毁（两条 GC 管线共用）：依赖反查（活动引用不销毁）→ 治理裁决 → 三步销毁。 */
    private boolean tryExpunge(Map<String, Object> r) {
        String id = (String) r.get("mem_id");
        String layer = (String) r.get("layer");
        List<String> dependents = mems.dependentIds(id);
        if (!dependents.isEmpty()) {
            log.info("gc skip {} (layer {}): {} active dependents", id, layer, dependents.size());
            return false;
        }
        Map<String, Object> meta = fromJson((String) r.get("meta_json"));
        MemView view = new MemView(id, (String) r.get("context_id"), (String) r.get("kind"),
                (String) r.get("name"), layer,
                meta.get("activation") instanceof Number a ? a.doubleValue() : 0.6, meta);
        LifecyclePolicy.Decision d = policy.decideExpunge(view, layer);
        if (d != LifecyclePolicy.Decision.ALLOW) {
            log.info("gc skip {} (layer {}): policy {}", id, layer, d);
            return false;
        }
        tx.executeWithoutResult(s -> {
            destroyForGc(id);
            schedule.onTaskDestroyed(id); // 参与衰减的层可衰减掉 fired/suspended 任务——收尾同 deadline 收尸（非任务无操作）
        });
        return true;
    }

    /** GC 销毁三步（与 MemoryService.destroy 同语义：状态翻转 / 删向量 / outbox delete——同组 repository 调用）。 */
    private void destroyForGc(String memId) {
        long now = System.currentTimeMillis();
        mems.markDestroyed(memId, now);
        outbox.deleteVector(memId);
        outbox.enqueue(memId, "delete", now);
    }

    // ---------------------------------------------------------------- 晋升

    /** 晋升缺省目标：默认 project（/root/main）；root 只收跨项目通用核心，经显式提升。 */
    public static final String DEFAULT_PROMOTION_TARGET = "/root/main";

    /** 晋升候选（doc 全文不截断——评估侧 agent 收尾批量评估要完整语义，候选个位~几十行）。 */
    public record PromotionCandidate(String memId, String name, String kind, String doc,
                                     double activation, Map<String, Object> meta) {}

    /** scan 结果：携生效 layer 与 threshold（调用方留痕 / 校准观测）。 */
    public record PromotionScanResult(String contextId, String layer, double threshold,
                                      List<PromotionCandidate> candidates) {}

    /** promote 单条结果：promoted（携 new_mem_id）/ skipped（携 reason）/ review（携 review_id）。 */
    public record PromoteItem(String memId, String name, String kind, String status,
                              String newMemId, String reason, Long reviewId) {}

    /** promote 结果：携解析后的目标 context（审计与响应同源）。 */
    public record PromoteResult(String target, List<PromoteItem> items) {}

    /**
     * 晋升候选扫描：session 层 context 内 activation 高于该层 promotion-threshold 的
     * active 行（走 idx_mem_scope，毫秒级）。评估性读取——不强化（load-context
     * 预注入同例：被列举非被使用）。
     */
    public PromotionScanResult promotionScan(String contextId) {
        String layer = requireSessionContext(contextId);
        double threshold = policy.params(layer).promotionThreshold();
        List<PromotionCandidate> candidates = lifecycle.promotionCandidates(contextId, threshold).stream()
                .map(r -> new PromotionCandidate(
                        (String) r.get("mem_id"), (String) r.get("name"), (String) r.get("kind"),
                        (String) r.get("doc"), ((Number) r.get("activation")).doubleValue(),
                        fromJson((String) r.get("meta_json")))).toList();
        return new PromotionScanResult(contextId, layer, threshold, candidates);
    }

    /**
     * 逐条克隆晋升至目标 context（缺省 {@link #DEFAULT_PROMOTION_TARGET}）。克隆是新行
     * 新 mem_id：activation 重置 0.6、剥生命周期字段（failed_count / deprecated /
     * last_decay_ms——上层从干净状态起步）、剥 approved（预批准的使命——免评估晋升
     * ——在克隆落位时已兑现，保留会让批准放大成跨层永久豁免）、meta.promoted_from
     * 记溯源；source 行不动（留 session 层按 τ 自然衰减）。幂等：目标层同名查重
     * （未销毁行占名）冲突跳过并回报，并发竞态由唯一索引兜住同样落 skip；无名 is 行
     * 无键可撞直接克隆。治理钩子 decidePromotion：DENY 跳过回报；REVIEW 入人工审核
     * 队列 reason='promotion'（未批准 = 不动作），入队在条目事务外即时提交。
     */
    public PromoteResult promote(List<String> memIds, String target) {
        return doPromote(memIds, target, false);
    }

    /**
     * 人工审核批准后的晋升（api/ReviewsController 编排调用）：跳过 decidePromotion
     * ——批准即治理结果（MemoryService.destroyApproved 同例）；同名幂等查重与
     * 克隆语义同 {@link #promote}。
     */
    public PromoteResult promoteApproved(List<String> memIds, String target) {
        return doPromote(memIds, target, true);
    }

    private PromoteResult doPromote(List<String> memIds, String target, boolean approved) {
        if (memIds == null || memIds.isEmpty()) {
            throw new BadRequestException("mem_ids is required");
        }
        String to = target == null || target.isBlank() ? DEFAULT_PROMOTION_TARGET : target;
        String toLayer = contexts.layerOf(to);
        if (toLayer == null) {
            throw new BadRequestException("unknown target context_id: " + to);
        }

        List<PromoteItem> out = new ArrayList<>();
        for (String id : memIds.stream().filter(s -> s != null && !s.isBlank()).distinct().toList()) {
            out.add(promoteOne(id, to, toLayer, approved));
        }
        log.info("promote target={} total={} promoted={} review={} skipped={}{}",
                to, out.size(), countStatus(out, "promoted"), countStatus(out, "review"),
                countStatus(out, "skipped"), approved ? " (approved)" : "");
        return new PromoteResult(to, out);
    }

    private PromoteItem promoteOne(String memId, String to, String toLayer, boolean approved) {
        List<Map<String, Object>> rows = lifecycle.promoteSourceRow(memId);
        if (rows.isEmpty()) {
            return new PromoteItem(memId, null, null, "skipped", null, "memory not found or not active", null);
        }
        Map<String, Object> r = rows.get(0);
        String name = (String) r.get("name");
        String kind = (String) r.get("kind");
        String fromLayer = (String) r.get("layer");
        Map<String, Object> meta = fromJson((String) r.get("meta_json"));

        if (name != null && mems.findActiveByName(to, name) != null) {
            return new PromoteItem(memId, name, kind, "skipped", null, "name already exists in target", null);
        }

        Map<String, Object> cloneMeta = new LinkedHashMap<>(meta);
        cloneMeta.remove("failed_count");
        cloneMeta.remove("deprecated");
        cloneMeta.remove("last_decay_ms");
        cloneMeta.remove("approved"); // 批准使命已兑现（免评估晋升落位），不放大成跨层永久豁免
        cloneMeta.put("activation", 0.6); // 重置：上层起步分，不继承 session 层的用进废退累计
        cloneMeta.put("promoted_from", memId); // 溯源（连续晋升时指向直接 source）
        if (!approved) { // 批准路径跳过钩子：人工批准即治理结果，不再 self-veto
            LifecyclePolicy.Decision d = policy.decidePromotion(new MemView(memId, (String) r.get("context_id"),
                    kind, name, fromLayer,
                    meta.get("activation") instanceof Number a ? a.doubleValue() : 0.6, meta), fromLayer, toLayer);
            if (d == LifecyclePolicy.Decision.REVIEW) {
                long reviewId = reviews.enqueue(memId, "promotion");
                return new PromoteItem(memId, name, kind, "review", null, null, reviewId);
            }
            if (d != LifecyclePolicy.Decision.ALLOW) {
                return new PromoteItem(memId, name, kind, "skipped", null, "denied by lifecycle policy", null);
            }
        }

        String newId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        String doc = (String) r.get("doc");
        String value = (String) r.get("value");
        try {
            tx.executeWithoutResult(s -> {
                mems.insert(newId, to, kind, name, doc, value, toJson(cloneMeta), now);
                outbox.enqueue(newId, "index", now);
                // 晋升即逻辑销毁源行（与克隆同事务，步骤口径同 destroy：翻状态+墓碑溯源 /
                // 删向量 / outbox delete / 任务依赖边摘除）——读面已统一 status='active' 过滤，
                // 源行销毁即全读面（search / 召回 / load_context / 列表 / 按名下钻）退场，
                // 同名活行+源行双显与双 forget 一并根治；克隆撞名抛 DuplicateKey 时整段
                // 回滚，源行不伤。
                mems.retirePromotedSource(memId, newId, now);
                schedule.onTaskDestroyed(memId);
                outbox.deleteVector(memId);
                outbox.enqueue(memId, "delete", now);
            });
        } catch (DuplicateKeyException e) {
            // 并发同名克隆竞态（查重与 INSERT 之间另一请求先落）→ 幂等跳过
            return new PromoteItem(memId, name, kind, "skipped", null, "name already exists in target", null);
        }
        log.info("promote retire source mem_id={} promoted_to={}", memId, newId);
        return new PromoteItem(memId, name, kind, "promoted", newId, null, null);
    }

    // ---------------------------------------------------------------- 显式过时

    /** deprecate 单条结果：deprecated / skipped（携 reason）；contextId 供审计（不出响应）。 */
    public record DeprecateItem(String memId, String contextId, String name, String kind,
                                String status, String reason) {}

    public record DeprecateResult(List<DeprecateItem> items) {}

    /**
     * 显式过时标记（晋升合并后退役被吸收的旧条 / 事实已知失效）：meta.deprecated=true，
     * 读侧即降权并标「（可能失效）」（search / load-context 同口径，查询期取值无需重索引）。
     * 全 kind 通用（与 /memories/failure 只管 defn/funcall 不同——那是失败计数语义，
     * 这是过时语义）。可逆：upsert 带 value 修正即重置（MemoryService 修正重置同源）。
     * 幂等：已 deprecated 再标仍返回 deprecated。reason 只进服务日志不落库
     * （审计面刻意最小——检索不记 q 原文同理；meta 管理面同例保持最小）。
     * 无治理钩子：状态可逆且不删数据，与 destroy / promotion 的不可逆闸不同级。
     */
    public DeprecateResult deprecate(List<String> memIds, String reason) {
        if (memIds == null || memIds.isEmpty()) {
            throw new BadRequestException("mem_ids is required");
        }
        List<DeprecateItem> out = new ArrayList<>();
        for (String id : memIds.stream().filter(s -> s != null && !s.isBlank()).distinct().toList()) {
            out.add(deprecateOne(id));
        }
        log.info("deprecate reason={} total={} deprecated={} skipped={}", reason, out.size(),
                out.stream().filter(i -> "deprecated".equals(i.status())).count(),
                out.stream().filter(i -> "skipped".equals(i.status())).count());
        return new DeprecateResult(out);
    }

    private DeprecateItem deprecateOne(String memId) {
        List<Map<String, Object>> rows = lifecycle.deprecateRowById(memId);
        if (rows.isEmpty()) {
            return new DeprecateItem(memId, null, null, null, "skipped", "memory not found or not active");
        }
        Map<String, Object> r = rows.get(0);
        lifecycle.markDeprecated(memId, true);
        return new DeprecateItem(memId, (String) r.get("context_id"), (String) r.get("name"),
                (String) r.get("kind"), "deprecated", null);
    }

    // ---------------------------------------------------------------- 会话评估标

    /** 会话收尾「已评估」打标（幂等）；崩溃接力据 session_eval 表判重。返回生效的评估时间。 */
    public long markEvaluated(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if (!contexts.exists(contextId)) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        lifecycle.insertEvaluated(contextId, System.currentTimeMillis());
        return lifecycle.evaluatedAt(contextId);
    }

    /** 遗留未评估 session：layer=session、有 active 记忆、未打标；created_at 升序（接力按时间先后处理）。 */
    public record UnevaluatedSession(String contextId, String label, long createdAt, int memories) {}

    public List<UnevaluatedSession> unevaluatedSessions(int limit) {
        return lifecycle.unevaluatedSessionRows(limit).stream()
                .map(r -> new UnevaluatedSession((String) r.get("context_id"), (String) r.get("label"),
                        ((Number) r.get("created_at")).longValue(), ((Number) r.get("mems")).intValue()))
                .toList();
    }

    /** scan 入参须是存在的 session 层 context（未知 400 / 非 session 400——扫描口径绑定会话收尾流）。 */
    private String requireSessionContext(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        String layer = contexts.layerOf(contextId);
        if (layer == null) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        if (!"session".equals(layer)) {
            throw new BadRequestException("promotion-scan expects a session-layer context, got layer: " + layer);
        }
        return layer;
    }

    // ---------------------------------------------------------------- 工具

    private static long countStatus(List<PromoteItem> items, String status) {
        return items.stream().filter(i -> status.equals(i.status())).count();
    }

    private static boolean truthy(Object o) {
        return Boolean.TRUE.equals(o) || "true".equalsIgnoreCase(String.valueOf(o));
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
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
