package com.meew.service;

import com.meew.config.SearchProperties;

import com.meew.repository.ContextRepository;
import com.meew.repository.SearchRepository;
import com.meew.exception.BadRequestException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 沿链载入领域服务（load-context）：无 query——会话恢复 / 调 LLM 前
 * 的「可用资源」预注入。资源面评分 = importance × freshness（乘法，设计口径
 * 「activation × 新鲜度」；与 search 的加权融合同信号不同公式：有 query 的
 * 相关性排序 vs 无 query 的高活跃载入，故不共用权重面）。链上全部 active 行
 * 参与排序（无候选机制——预注入要的正是「都有哪些」）；资源面的 topk / doc 截断 /
 * 按 layer 衰减复用 {@link SearchProperties}（同一语义同一配置源）。
 *
 * <p>响应双区（{@link Outcome}，不相交按构造）：<b>results</b> = 资源面
 * （全 kind 技能 + is@session 工作记忆）——注入面的「近期活跃」区（activation ×
 * freshness：持续在用的行 freshness≈1 即纯热度；两信号同 τ，久未触碰双重折损），
 * 客户端 topk 截断；<b>ambient</b> = 恒注入区——链上 is@非 session 层（缺省
 * project/root，自定义稳定层自动纳入）的「当前项目稳定约定与背景」，服务端
 * {@code ambient-topk}（缺省见配置、0 = 关）截断。
 *
 * <p>恒注入区的顺序与资源面无关、不随热度变：<b>所在层离根近的在前（root 最前），层内按创建
 * 先后</b>，创建时间相同的按 mem_id。这样选是为了两件事：一是稳定——已注入的条目不会因为别的条目
 * 热度上升而换位或掉出去；二是前缀缓存——注入内容逐请求拼在提示词开头，开头逐字节相同才命中
 * 缓存，按热度排会让顺序隔几次会话就变一次。代价是区满以后新条目排在最后、不被注入，想让它
 * 生效要调大区宽或清掉旧条目。恒注入区行的 doc 给全文，不做资源面那套头尾截断。
 * 区宽两层：ambient-topk 缺省走服务端配置、请求可选覆盖
 * （topk 原即请求参数）——「mem 缺省、客户端可设」。
 * deprecated / superseded 的 is@非 session 整区排除（非降权——稳定约定已失效
 * 即不注入；is@session 的 deprecated 仍在 results 降权，与 search 同口径）。
 * 溢出第 ambient-topk+1 名起不预注入、search 仍可达。
 */
@Service
public class LoadContextService {

    /** 资源面输出顺序：分高；并列 tie-break 沿用 search 元信息段（无 name-pinned 段）。 */
    private static final Comparator<Scored> ORDER =
            Comparator.comparing((Scored s) -> -s.score)
                    .thenComparing(s -> !s.r().reviewed())
                    .thenComparing(s -> -s.r().trust())
                    .thenComparing(s -> -s.r().updatedAt())
                    .thenComparing(s -> -s.r().activation())
                    .thenComparing(s -> s.r().memId());

    private final SearchRepository searchRepo;
    private final ContextRepository contexts;
    private final SearchProperties cfg;

    public LoadContextService(SearchRepository searchRepo, ContextRepository contexts, SearchProperties cfg) {
        this.searchRepo = searchRepo;
        this.contexts = contexts;
        this.cfg = cfg;
    }

    /** results（资源面 =「近期活跃」区）+ ambient（恒注入区）；两区按构造不相交（is@非 session 恒不进 results）。 */
    public record Outcome(List<SearchService.Hit> results, List<SearchService.Hit> ambient) {}

    /** 恒注入区成员资格：is 且直属层非 session（session 层 is 是会话工作记忆，属资源面）。 */
    private static boolean ambientMember(SearchRepository.Candidate row) {
        return "is".equals(row.kind()) && !"session".equals(row.layer());
    }

    /** 恒注入区输出顺序：所在节点在链上的位置（离根近的在前）→ 创建时间 → mem_id。 */
    private static Comparator<Scored> ambientOrder(Map<String, Integer> depthOf) {
        return Comparator.<Scored>comparingInt(s -> depthOf.getOrDefault(s.r().contextId(), Integer.MAX_VALUE))
                .thenComparingLong(s -> s.r().createdAt())
                .thenComparing(s -> s.r().memId());
    }

    @Transactional(readOnly = true)
    public Outcome load(String contextId, Integer topk, Integer ambientTopk) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        int k = zoneWidth(topk == null ? cfg.topkDefault() : topk, "topk", false);
        int amb = zoneWidth(ambientTopk == null ? cfg.ambientTopk() : ambientTopk, "ambient_topk", true);
        // 链自根向叶有序：下标即「离根多远」，恒注入区按它分层（根在下标 0，最先）
        List<String> chain = contexts.chainTopDown(contextId);
        Map<String, Integer> depthOf = new HashMap<>();
        for (int i = 0; i < chain.size(); i++) {
            depthOf.put(chain.get(i), i);
        }

        long now = System.currentTimeMillis();
        List<Scored> resultsPool = new ArrayList<>();
        List<Scored> ambientPool = new ArrayList<>();
        for (SearchRepository.Candidate row : searchRepo.chainCandidates(chain)) {
            boolean ambient = ambientMember(row);
            if (ambient && (row.deprecated() || row.superseded())) {
                continue; // 失效/被替代的稳定约定不注入（排除即语义，非降权）
            }
            double freshness = Math.exp(
                    -Math.max(0, (now - row.updatedAt()) / 86_400_000.0) / cfg.decayDaysFor(row.layer()));
            double s = row.activation() * freshness;
            if (row.deprecated()) {
                s *= cfg.deprecatedFactor(); // 与 search 同口径：deprecated 降权（仅 results 区可达）
            }
            if (row.superseded()) {
                s *= cfg.supersededFactor(); // 与 search 同口径：旧值降权（标注走 meta 透传，不加 doc 尾缀）
            }
            (ambient ? ambientPool : resultsPool).add(new Scored(row, s));
        }
        resultsPool.sort(ORDER);
        ambientPool.sort(ambientOrder(depthOf)); // 热度不参与恒注入区的排序，也不决定谁入选
        return new Outcome(
                resultsPool.stream().limit(k).map(s -> toResourceHit(s.r())).toList(),
                ambientPool.stream().limit(amb).map(s -> toAmbientHit(s.r())).toList());
    }

    /** 区宽归一：ambient 允许 0 = 区关；越界 fail-fast（与 topk 同口径）。 */
    private int zoneWidth(int v, String name, boolean allowZero) {
        int lo = allowZero ? 0 : 1;
        if (v < lo || v > cfg.topkMax()) {
            throw new BadRequestException(name + " must be between " + lo + " and " + cfg.topkMax());
        }
        return v;
    }

    /** 资源面行：白名单与截断同 search（复用其 Hit 形状，两条读路径同一契约）；deprecated 标注同口径。 */
    private SearchService.Hit toResourceHit(SearchRepository.Candidate r) {
        String doc = DocAbbrev.abbreviate(r.doc(), cfg.docMaxChars()); // 头尾截断（呈现层，见 DocAbbrev）
        if (r.deprecated()) {
            doc = doc + cfg.deprecatedSuffix(); // doc 标注（仅呈现层不落库）
        }
        return new SearchService.Hit(r.memId(), r.name(), r.kind(), doc, metaOf(r),
                null, null, SearchService.deriveSig(r.kind(), r.value()));
    }

    /** 恒注入区行：doc 给全文，不截断、不加尾注。这一区放的是条款、规则、操作步骤，截掉中段剩下的
     *  往往没法用；条数由区宽控制，单条太长由用户自己精简内容。 */
    private SearchService.Hit toAmbientHit(SearchRepository.Candidate r) {
        return new SearchService.Hit(r.memId(), r.name(), r.kind(), r.doc(), metaOf(r));
    }

    private static Map<String, Object> metaOf(SearchRepository.Candidate r) {
        Map<String, Object> meta = new LinkedHashMap<>(r.meta());
        meta.put("version", r.version()); // 派生字段读出注入（与 item/search 同口径）
        meta.put("layer", r.layer()); // 行属层透出（root 只读标记的面，同 SearchService.toHit）
        return meta;
    }

    private record Scored(SearchRepository.Candidate r, double score) {}
}
