package com.meew.service;

import com.meew.config.VerbatimProperties;
import com.meew.exception.BadRequestException;
import com.meew.repository.ContextRepository;
import com.meew.repository.VerbatimRepository;
import com.meew.repository.VerbatimRepository.FtHit;
import com.meew.repository.VerbatimRepository.Row;
import com.meew.service.embed.EmbeddingClient;
import com.meew.service.embed.Vectors;
import com.meew.service.search.SearchQueryNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 原文层检索：三路召回（SQL 在 {@link VerbatimRepository}，镜像条目面形态）+
 * 作用域自选（形态 1——「读时 scope 选择」替代晋升）。
 *
 * 与条目面检索的语义差（两类两物）：
 * <ul>
 * <li><b>作用域换向</b>：条目面沿链闭包向上（chainIds，session 看得见 project）；
 *   原文面读窗<b>单源在服务端配置</b>——请求不传 scope（产品客户端的常态）按
 *   lmg.mem.verbatim.scope（缺省 auto：session 锚 → 挂靠 project 子树跨会话，
 *   其余层 → 自身子树，见 {@link #resolveScope}）；显式 scope 参数
 *   （self 本会话 / descendants 子树）是 bench 的选面能力，服务端可用
 *   lmg.mem.verbatim.scope-lock 整参关掉（关后传了也不起作用）。跨会话可见性
 *   由服务端读窗承担，不走晋升。
 * <li><b>评分只认证据</b>：score 融合两路证据（向量相似度 / 词面包含率），形态由
 *   lmg.mem.verbatim.fusion 定——weighted（缺省）加权和（vectorWeight /
 *   fulltextWeight，缺省 0.60/0.15 同条目面起步；词面是包含率信号、长行系统性
 *   偏高，按权重封顶、两路证据都进排序），max 两路取优（旧形态回拨位——单一
 *   强路即成立）。无 activation / importance / freshness 先验（原文无生命周期
 *   机器可查，先验不存在即不引入）；
 *   准入单条件 score ≥ min_score（无 matched 双条件的冷启动考量——原文行
 *   无复用断档面）。并列时新行优先（ts DESC：原文重时间，同分取新是排序语义
 *   本身，不是先验）。
 * <li><b>读不加热</b>：无命中强化、无 reinforce 钩子（usage-driven 机器不辖原文）。
 * <li><b>单 query</b>：无变体扩展 / name 精确路（原文行无 name——技能名强信号
 *   是条目面的钥匙）。
 * </ul>
 *
 * 不开事务：方法内各查询自提交、无跨语句一致性诉求，也没有外层只读事务可被
 * PG 单语句失败污染（条目面 vectorTx 的 REQUIRES_NEW 是为保护外层 @Transactional，
 * 这里没有外层），向量路 SQL 失败直接降级 0 分。
 */
@Service
public class VerbatimSearchService {

    private static final Logger log = LoggerFactory.getLogger(VerbatimSearchService.class);

    /** 输出顺序：分高优先，并列新行优先（ts / seq 倒序），context 兜底稳定。 */
    private static final Comparator<Scored> ORDER =
            Comparator.comparing((Scored s) -> -s.score)
                    .thenComparing(s -> -s.row.ts())
                    .thenComparing(s -> s.row.contextId())
                    .thenComparing(s -> -s.row.seq())
                    .thenComparing(s -> s.row.vbId());

    private static final Set<String> SCOPES = Set.of("self", "descendants", "auto");
    private static final int TOPK_DEFAULT = 8;
    private static final int TOPK_MAX = 32;
    private static final int CANDIDATE_MULTIPLIER = 4;
    private static final double MIN_SCORE_DEFAULT = 0.05;
    private static final int RECENT_DEFAULT = 32;
    private static final int RECENT_MAX = 200;

    /** 同团附带缺省配额：**0=关**（同条目面 CLUSTERS_ATTACH_DEFAULT 口径——消费方显式传参开启）。 */
    public static final int CLUSTERS_ATTACH_DEFAULT = 0;
    /** 请求级 clusters 配额上限（同条目面口径：防超额附带面）。 */
    public static final int CLUSTERS_QUOTA_MAX = 8;

    private final VerbatimRepository verbatims;
    private final ContextRepository contexts;
    private final EmbeddingClient embeddings;
    private final VerbatimProperties cfg;

    public VerbatimSearchService(VerbatimRepository verbatims, ContextRepository contexts,
                                 EmbeddingClient embeddings, VerbatimProperties cfg) {
        this.verbatims = verbatims;
        this.contexts = contexts;
        this.embeddings = embeddings;
        this.cfg = cfg;
    }

    /** 检索结果行：原文全文不截断（预算归客户端注入面管），meta 透传；score/matched
     *  常态外带（强弱命中可辨），recent 路无 query 语义恒 null。 */
    public record Hit(String vbId, String contextId, int seq, long ts, String turnRole,
                      String text, Map<String, Object> meta, Double score, Integer matched) {}

    /** 同团附带块行：团号（meta.engram）+ 成员原文行（呈现拼接归客户端）。 */
    public record ClusterAttach(String cluster, List<String> docs) {}

    /** 检索产出：命中 + 降级标记（同条目面口径：vector-embed / vector-sql）。 */
    public record Outcome(List<Hit> hits, Set<String> degraded, List<ClusterAttach> clusters) {}

    /**
     * 原文检索：单 query、scope 自选。降级纪律同条目面——查询向量化失败 /
     * 向量路 SQL 失败不炸检索（降级 0 分、degraded 外带），词面路即时可见。
     */
    public Outcome search(String q, String contextId, String scope, Integer topk,
                          Double minScore, Integer clusterQuota) {
        if (q == null || q.isBlank()) {
            throw new BadRequestException("q is required");
        }
        int k = validateCommon(contextId, scope, topk, minScore, clusterQuota);
        double gate = minScore != null ? minScore : MIN_SCORE_DEFAULT;
        String query = q.trim();
        List<String> scopeIds = resolveScope(contextId, scope);
        int quota = clusterQuota == null ? CLUSTERS_ATTACH_DEFAULT : clusterQuota;

        Set<String> degraded = new LinkedHashSet<>();
        Map<String, Double> vecScores = Map.of();
        float[] qvec;
        try {
            qvec = embeddings.embed(query);
        } catch (Exception e) {
            log.warn("verbatim query embedding failed, vector route skipped: {}", e.getMessage());
            degraded.add("vector-embed");
            qvec = null;
        }
        int limit = k * CANDIDATE_MULTIPLIER;
        if (qvec != null) {
            String literal = Vectors.literal(qvec);
            try {
                vecScores = verbatims.vectorScores(literal, scopeIds, limit);
            } catch (DataAccessException e) {
                log.error("verbatim vector route SQL failed, degraded to 0: {}", e.getMessage());
                degraded.add("vector-sql");
                vecScores = Map.of();
            }
        }
        Map<String, FtHit> ftScores = verbatims.fulltextScores(
                SearchQueryNormalizer.expandQueryTerms(query), query,
                SearchQueryNormalizer.hasTrgmSource(query), scopeIds, limit);

        Set<String> ids = new LinkedHashSet<>();
        ids.addAll(vecScores.keySet());
        ids.addAll(ftScores.keySet());
        if (ids.isEmpty()) {
            return new Outcome(List.of(), degraded, List.of());
        }

        List<Scored> scored = new ArrayList<>();
        for (Row r : verbatims.rowsByIds(ids)) {
            double vs = vecScores.getOrDefault(r.vbId(), 0.0);
            FtHit ft = ftScores.getOrDefault(r.vbId(), FtHit.NONE);
            double score = fuse(vs, ft.fsim());
            if (score >= gate) {
                scored.add(new Scored(r, score, ft.matched()));
            }
        }
        scored.sort(ORDER);
        List<Hit> hits = scored.stream()
                .limit(k)
                .map(s -> new Hit(s.row.vbId(), s.row.contextId(), s.row.seq(), s.row.ts(),
                        s.row.turnRole(), s.row.text(), s.row.meta(), s.score, s.matched))
                .toList();
        log.info("verbatim search ctx={} scope={} hits={}/{} degraded={}",
                contextId, scope, hits.size(), scored.size(), degraded);
        return new Outcome(hits, degraded, attachClusters(hits, scopeIds, quota));
    }

    /** 融合分派（lmg.mem.verbatim.fusion）：weighted（缺省）两路加权和——两路证据
     *  都进排序、词面按权重封顶（包含率信号对长行系统性偏高，取优形态下单一强路
     *  一票定序）；max 两路取优整式保留（旧形态回拨位）。gate 与排序消费融合后的
     *  分，准入语义不变。 */
    private double fuse(double vectorSim, double fsim) {
        return "max".equals(cfg.fusion())
                ? Math.max(vectorSim, fsim)
                : cfg.vectorWeight() * vectorSim + cfg.fulltextWeight() * fsim;
    }

    /**
     * 时间序读面：scope 内最新 n 行、升序返回（旧→新＝会话回放序，注入面直用）。
     * 无 query 语义——不检索、不降级、无附带。
     */
    public List<Hit> recent(String contextId, String scope, Integer limit) {
        validateCommon(contextId, scope, null, null, null);
        int n = limit == null ? RECENT_DEFAULT : limit;
        if (n < 1 || n > RECENT_MAX) {
            throw new BadRequestException("limit must be between 1 and " + RECENT_MAX);
        }
        return verbatims.recentRows(resolveScope(contextId, scope), n).stream()
                .map(r -> new Hit(r.vbId(), r.contextId(), r.seq(), r.ts(),
                        r.turnRole(), r.text(), r.meta(), null, null))
                .toList();
    }

    /**
     * 同团附带（纯直查零检索）：命中行带 meta.engram 团号 → scope 内按团号直查同团
     * 原文。纪律同条目面 attachDomains（现拼形态）：命中序去重（同团多命中只附一块）、
     * 已在命中列表的成员不重附（按 vb_id）、配额截断、空团静默跳过；不进准入
     * （附带呈现 ≠ 命中）。成员序 = (context_id, seq) 会话回放序（SQL 保序，团内时序服务端可依）。
     */
    private List<ClusterAttach> attachClusters(List<Hit> hits, List<String> scopeIds, int quota) {
        if (quota <= 0 || hits.isEmpty()) {
            return List.of();
        }
        Set<String> hitIds = new LinkedHashSet<>();
        for (Hit h : hits) {
            hitIds.add(h.vbId());
        }
        Set<String> want = new LinkedHashSet<>(); // 命中序候选团（多命中同团去重）
        for (Hit h : hits) {
            if (h.meta().get("engram") instanceof String c && !c.isBlank()) {
                want.add(c);
            }
        }
        if (want.isEmpty()) {
            return List.of();
        }
        Map<String, List<Row>> byCluster = new HashMap<>();
        for (Row r : verbatims.clusterRows(scopeIds, List.copyOf(want))) {
            byCluster.computeIfAbsent((String) r.meta().get("engram"), k -> new ArrayList<>()).add(r);
        }
        List<ClusterAttach> out = new ArrayList<>();
        for (String c : want) {
            if (out.size() >= quota) {
                break;
            }
            List<String> docs = new ArrayList<>();
            for (Row r : byCluster.getOrDefault(c, List.of())) {
                if (!hitIds.contains(r.vbId())) {
                    docs.add(r.text());
                }
            }
            if (!docs.isEmpty()) {
                out.add(new ClusterAttach(c, docs));
            }
        }
        return out;
    }

    /** scope → context id 集：self = 单点（存在性校验同写口），descendants = 子树闭包，
     *  auto = 按锚自身 layer 定扩张（session 层锚 → 挂靠 project 子树〔跨会话窗〕；
     *  其余层锚 → 自身子树。锚的 layer/parent 是服务端自身数据——不依赖客户端命名
     *  约定；未来多租户细化〔如仅本 key 会话〕落策略层，不动这条几何规则）。
     *  session 直挂 /root 时挂靠即 /root、视野随挂靠（全树）——挂到哪看到哪，
     *  语义一致不特判。生效 scope 的选取见 {@link #effectiveScope}。 */
    private List<String> resolveScope(String contextId, String scope) {
        String s = effectiveScope(scope);
        if ("auto".equals(s)) {
            ContextRepository.Node n = contexts.find(contextId);
            if (n == null) {
                throw new BadRequestException("unknown context_id: " + contextId);
            }
            if ("session".equals(n.layer()) && n.parentId() != null) {
                return contexts.treeIds(n.parentId());
            }
            return contexts.treeIds(contextId);
        }
        if ("descendants".equals(s)) {
            return contexts.treeIds(contextId);
        }
        if (!contexts.exists(contextId)) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        return List.of(contextId);
    }

    /** 实际生效的读窗：参数被锁（lmg.mem.verbatim.scope-lock）或未传 → 服务端配置值
     *  （lmg.mem.verbatim.scope，缺省 auto）；未锁且显式传了 → 请求值（bench 的
     *  显式选面能力）。产品客户端从不传 scope——读窗单源在服务端配置，不存在
     *  「客户端说 self、服务端配了子树」的两个真相源。 */
    private String effectiveScope(String requested) {
        if (cfg.scopeLock() || requested == null || requested.isBlank()) {
            return cfg.scope();
        }
        return requested;
    }

    /** 公共参数校验（search / recent 共用）：context 必填、scope 枚举（仅未锁时——
     *  锁 = 参数面整体消失，不生效也不校验）、可选数值域。配置级 scope 在
     *  VerbatimProperties 构造时已 fail-fast。 */
    private int validateCommon(String contextId, String scope, Integer topk,
                               Double minScore, Integer clusterQuota) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if (!cfg.scopeLock() && scope != null && !scope.isBlank() && !SCOPES.contains(scope)) {
            throw new BadRequestException("scope must be self, descendants or auto");
        }
        if (topk != null && (topk < 1 || topk > TOPK_MAX)) {
            throw new BadRequestException("topk must be between 1 and " + TOPK_MAX);
        }
        if (minScore != null && (minScore < 0 || minScore > 1)) {
            throw new BadRequestException("min_score must be between 0 and 1");
        }
        if (clusterQuota != null && (clusterQuota < 0 || clusterQuota > CLUSTERS_QUOTA_MAX)) {
            throw new BadRequestException("clusters must be between 0 and " + CLUSTERS_QUOTA_MAX);
        }
        return topk == null ? TOPK_DEFAULT : topk;
    }

    /** 评分行：score 扛准入与排序，matched 外带（词项命中数，向量单路命中为 0）。 */
    private record Scored(Row row, double score, int matched) {}
}
