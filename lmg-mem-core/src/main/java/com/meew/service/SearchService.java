package com.meew.service;

import com.meew.config.SearchProperties;

import com.meew.repository.ContextRepository;
import com.meew.repository.MemoryRepository;
import com.meew.repository.SearchRepository;
import com.meew.repository.SearchRepository.Candidate;
import com.meew.repository.SearchRepository.FtHit;
import com.meew.exception.BadRequestException;
import com.meew.service.embed.EmbeddingClient;
import com.meew.service.embed.Vectors;
import com.meew.service.search.SearchQueryNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 检索领域服务：三路召回 + 加权融合 + 作用域强制。
 *
 * 三路（SQL 在 SearchRepository）：向量（halfvec 表达式距离，与既有 HNSW 表达式
 * 索引同口径）/ 全文（GREATEST(trgm 相似度, 词项包含率)——词面候选逐词项 GIN
 * 探测计数，词面薄（不足 limit）且 query 含 ASCII 字母数字时才补 search_head
 * 的 trgm KNN 模糊候选；trgm 对 CJK 盲（纯中文 query 短路掉相似度），中文靠
 * 包含率、CJK 词项展开为字符 bigram，见 {@link #expandQueryTerms}）/ name 精确
 * （技能名强信号，越过 min_score 直取前排）。
 * repository 只管作用域过滤与各路 top-N 候选，融合公式单点在
 * {@link #fuse}——透明、逐权重可测；准入双条件（满足其一）：证据分
 * （vector+fulltext）≥ min_score，或全文路词项命中数 ≥ min_matched_terms；
 * importance/freshness 先验只参与排序不抬门槛（先验底分会击穿门槛——新鲜行 ≈0.19 vs min_score 0.05）。
 *
 * 缺路记 0 分不排除（设计一致性口径：新写入短暂不可向量检索属预期，
 * 查询向量化失败同理——向量路降级 0 分而非 500，全文 / name 路即时可见）；
 * 降级不再静默：embed 失败 / 向量路 SQL 失败置 {@link Outcome#degraded} 标记，
 * 随响应外带（评测与调用方可判「这次没走全三路」）。向量路查询走
 * REQUIRES_NEW 内层事务——PG 单语句错误会 abort 所在事务，在内层失败
 * 只回滚内层，外层只读事务不被污染、全文 / name 路照常执行。
 * 多组同义 query 各自召回后按 mem 取最高分去重；q[0]（原问句）保权——变体
 * 召回的 total 按 variantFactor 折算（evidence/matched 准入面不折算）。
 */
@Service
public class SearchService {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    /** 输出顺序：name 前排 → 分高；并列时冲突消解 tie-break：reviewed > trust > 新近 > 活跃，mem_id 兜底稳定。 */
    private static final Comparator<Scored> ORDER =
            Comparator.comparing((Scored s) -> !s.pinned)
                    .thenComparing(s -> -s.score)
                    .thenComparing(s -> !s.c.reviewed())
                    .thenComparing(s -> -s.c.trust())
                    .thenComparing(s -> -s.c.updatedAt())
                    .thenComparing(s -> -s.c.activation())
                    .thenComparing(s -> s.c.memId());

    private final SearchRepository searchRepo;
    private final ContextRepository contexts;
    private final EmbeddingClient embeddings;
    private final SearchProperties cfg;
    /** 域直查面（同源附带读与域名全集——按 meta.domain 取行，非检索管线）。 */
    private final MemoryRepository memories;
    /** 向量路专用内层事务（REQUIRES_NEW + readOnly）：SQL 失败只 abort 内层，外层不被污染。 */
    private final TransactionTemplate vectorTx;

    public SearchService(SearchRepository searchRepo, ContextRepository contexts, EmbeddingClient embeddings,
                         SearchProperties cfg, MemoryRepository memories, PlatformTransactionManager txManager) {
        this.searchRepo = searchRepo;
        this.contexts = contexts;
        this.embeddings = embeddings;
        this.cfg = cfg;
        this.memories = memories;
        this.vectorTx = new TransactionTemplate(txManager);
        this.vectorTx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        this.vectorTx.setReadOnly(true);
        this.vectorTx.afterPropertiesSet();
    }

    /**
     * 检索结果行：白名单字段（value / emb_* 等内部列不出域层；sig 为 value 的
     * 单向派生——defn 调用签名「名(形参…)」，供注入面 funcall 直用，value 本体不外带）。
     * evidence / matched 常态外带——准入证据分与词项命中数（检索结果强弱信号，
     * 弱命中可辨），调用方亦可本地复算门槛；load-context 路无 query 语义，
     * 恒 null。
     */
    public record Hit(String memId, String name, String kind, String doc, Map<String, Object> meta,
                      Double evidence, Integer matched, String sig) {
        public Hit(String memId, String name, String kind, String doc, Map<String, Object> meta) {
            this(memId, name, kind, doc, meta, null, null, null);
        }
    }

    /** defn value `(define (名 形参…) body)` → 调用签名串「名(形参1, 形参2)」（无参 → 裸名）。
     *  非 defn / 无 value / 非 define 形态 → null（注入面不注签名）。与 agent 客户端
     *  parseSkillSig 同格式（注入行渲染双实现，两端口径一致）。 */
    private static final java.util.regex.Pattern DEFINE_SIG =
            java.util.regex.Pattern.compile("\\(\\s*define\\s*\\(\\s*([^\\s)]+)\\s*([^)]*)\\)");

    public static String deriveSig(String kind, String value) {
        if (!"defn".equals(kind) || value == null) {
            return null;
        }
        java.util.regex.Matcher m = DEFINE_SIG.matcher(value);
        if (!m.find()) {
            return null;
        }
        String params = m.group(2).trim().replaceAll("\\s+", ", ");
        return params.isEmpty() ? m.group(1) : m.group(1) + "(" + params + ")";
    }

    /** 检索产出：命中 + 降级标记（vector-embed = 查询向量化失败；vector-sql = 向量路 SQL 失败）。 */
    public record Outcome(List<Hit> hits, Set<String> degraded, List<DomainAttach> domains) {}

    /** 同源附带块行：域名 + 全景行（「条目名：一句话」整行，读时按 meta.domain 现拼，
     *  呈现拼接归客户端）。 */
    public record DomainAttach(String domain, List<String> items) {}

    /** 同源附带缺省配额（每轮最多附带的域数；请求级 domains 参数可覆盖，0=关——与 agent 客户端 DOMAIN_ATTACH_MAX 同值）。 */
    public static final int DOMAINS_ATTACH_DEFAULT = 3;
    /** 请求级 domains 配额上限（防超额附带面：一次检索的域全景行数天花板）。 */
    public static final int DOMAINS_QUOTA_MAX = 8;

    /**
     * 同源附带（读呈现，纯直查零检索·**现拼形态**）：命中条目带 meta.domain →
     * 沿链按 domain 全等直查同域成员行 → 读时现拼域全景行（聚合无独立清单条目，
     * 域清单写形已退役）。跨会话综合题（「一共做过哪些 X」）的读侧补面——命中即
     * 见所属域全景，不必再查一轮。
     * 纪律（与 agent 客户端同源附带同口径）：命中序去重（同域多命中只附一块）、
     * 已在命中列表的成员不重附（按 mem_id）、配额截断、查无成员 / 空域静默跳过。
     * 语义边界：**直查不走 search 管线**——不参与准入评分（弱命中域也附：成员命中
     * 已证明域相关）、不触发命中强化（附带呈现 ≠ 命中，reinforce 只吃 hits）。
     * 排除面（直查 SQL 内）：已替代行（superseded_by）与域清单遗留行
     * （cognitive=domain-summary）。成员序按 mem_id；域是集合语义，无链序遮蔽。
     */
    public List<DomainAttach> attachDomains(List<Hit> hits, List<String> chain, int quota) {
        if (quota <= 0 || hits.isEmpty()) {
            return List.of();
        }
        Set<String> hitIds = new LinkedHashSet<>();
        for (Hit h : hits) {
            hitIds.add(h.memId());
        }
        Set<String> want = new LinkedHashSet<>(); // 命中序候选域（多命中同域去重）
        for (Hit h : hits) {
            if (h.meta().get("domain") instanceof String d && !d.isBlank()) {
                want.add(d);
            }
        }
        if (want.isEmpty()) {
            return List.of();
        }
        Map<String, List<Map<String, Object>>> byDomain = new HashMap<>();
        for (Map<String, Object> r : memories.domainMemberRows(List.copyOf(want), chain)) {
            byDomain.computeIfAbsent((String) r.get("domain"), k -> new ArrayList<>()).add(r);
        }
        List<DomainAttach> out = new ArrayList<>();
        for (String d : want) {
            if (out.size() >= quota) {
                break;
            }
            List<String> items = new ArrayList<>();
            for (Map<String, Object> r : byDomain.getOrDefault(d, List.of())) {
                if (hitIds.contains(r.get("mem_id"))) {
                    continue; // 成员已在命中列表：呈现归命中行，不重复占附带面
                }
                String line = panoramaLine((String) r.get("name"), (String) r.get("doc"));
                if (line != null) {
                    items.add(line);
                }
            }
            if (!items.isEmpty()) {
                out.add(new DomainAttach(d, items));
            }
        }
        return out;
    }

    /** 全景行装配：「名：doc 首句截断」整行（枚举完备性优先——行是成员身份锚，
     *  措辞取 doc 首句即可；跨会话措辞翻新由条目本体的值对账承担）。无名行挂不上
     *  按名锚点（与写侧「无名条目不回填 domain」同口径），跳过返回 null。 */
    private static String panoramaLine(String name, String doc) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String s = doc == null ? "" : doc.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^[^\\n。！？；]*[。！？；]?").matcher(s);
        String first = (m.find() ? m.group() : s).trim();
        if (first.length() > 48) {
            first = first.substring(0, 47) + "…";
        }
        return name + "：" + (first.isEmpty() ? "（无描述）" : first);
    }

    /**
     * 域名全集（直查零检索）：沿链取全部现有域名（active、未替代、非域清单遗留），
     * 字典序。消费面 = 晋升评估提示词的「现有域名清单」——同主题沿用既有名，
     * 全等语义下的命名收敛锚点（相似度不进任何裁决位）。
     */
    @Transactional(readOnly = true)
    public List<String> listDomainNames(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        return memories.domainNames(contexts.chainIds(contextId));
    }

    /**
     * minScoreOverride：请求级覆盖准入门槛（诊断/评测例外，缺省 null = 服务配置，
     * 与 reinforce=false 同类：不改库状态的读路径）。归因探针传 0 拿门槛前候选
     * （配 evidence/matched 外带），真实门槛效果由调用方本地复算；只动门槛，
     * 不动召回路、排序与命中强化。合法域 [0,1]。
     */
    @Transactional(readOnly = true)
    public Outcome search(List<String> queries, String contextId, String kind, Integer topk,
                          Double minScoreOverride, Integer domainQuota) {
        List<String> qs = SearchQueryNormalizer.normalizeQueries(queries);
        String kindFilter = SearchQueryNormalizer.normalizeKind(kind);
        int k = topk == null ? cfg.topkDefault() : topk;
        if (k < 1 || k > cfg.topkMax()) {
            throw new BadRequestException("topk must be between 1 and " + cfg.topkMax());
        }
        if (minScoreOverride != null && (minScoreOverride < 0 || minScoreOverride > 1)) {
            throw new BadRequestException("min_score must be between 0 and 1");
        }
        if (domainQuota != null && (domainQuota < 0 || domainQuota > DOMAINS_QUOTA_MAX)) {
            throw new BadRequestException("domains must be between 0 and " + DOMAINS_QUOTA_MAX);
        }
        double gate = minScoreOverride != null ? minScoreOverride : cfg.minScore();
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        long t0 = System.nanoTime(); // 检索观测行分段计时（embed / vec / ft / asm + total）
        List<String> chain = contexts.chainIds(contextId);

        // 查询向量化失败不炸整个检索（联调实测：embedding 端点间歇超时曾让 search 整体 500）——
        // 向量路按「缺路记 0 分不排除」既定口径降级（全文 / name 路即时可用），warn 留痕不重试
        //（重试会把端点超时叠加进检索延迟；写路径的 embedding 失败仍由 worker 退避重试兜底）。
        Set<String> degraded = new LinkedHashSet<>();
        List<float[]> qvecs;
        long embedStart = System.nanoTime();
        try {
            qvecs = embeddings.embedBatch(qs); // 多 query 一次批量取
        } catch (Exception e) {
            log.warn("query embedding failed, vector route skipped: {}", e.getMessage());
            degraded.add("vector-embed");
            qvecs = null;
        }
        long embedNs = System.nanoTime() - embedStart;
        int limit = k * cfg.candidateMultiplier();

        List<Map<String, Double>> vecScores = new ArrayList<>();
        List<Map<String, FtHit>> ftScores = new ArrayList<>();
        Set<String> nameIds = new LinkedHashSet<>();
        long vectorNs = 0;
        long ftNs = 0;
        for (int i = 0; i < qs.size(); i++) {
            if (qvecs != null) {
                final String literal = Vectors.literal(qvecs.get(i)); // λ 捕获需 effectively final
                long t = System.nanoTime();
                try {
                    // REQUIRES_NEW 内层事务里执行：失败（表缺失 / 超时等）只 abort 内层，
                    // 外层只读事务不被 PG 的 aborted 状态污染，全文 / name 路照常
                    Map<String, Double> v = vectorTx.execute(
                            st -> searchRepo.vectorScores(literal, chain, kindFilter, limit));
                    vecScores.add(v == null ? Map.<String, Double>of() : v);
                } catch (DataAccessException e) {
                    log.error("vector route SQL failed, degraded to 0: {}", e.getMessage());
                    degraded.add("vector-sql");
                    vecScores.add(Map.of());
                }
                vectorNs += System.nanoTime() - t;
            } else {
                vecScores.add(Map.of());
            }
            // 词面路：terms 已展开（CJK bigram + 拉丁切段），trgm 仍用原 query（见 expandQueryTerms）
            long t = System.nanoTime();
            String q = qs.get(i);
            ftScores.add(searchRepo.fulltextScores(SearchQueryNormalizer.expandQueryTerms(q), q,
                    SearchQueryNormalizer.hasTrgmSource(q), chain, kindFilter, limit));
            ftNs += System.nanoTime() - t;
        }
        long t = System.nanoTime();
        nameIds.addAll(searchRepo.nameMatches(qs, chain, kindFilter));
        ftNs += System.nanoTime() - t;

        Set<String> ids = new LinkedHashSet<>();
        vecScores.forEach(m -> ids.addAll(m.keySet()));
        ftScores.forEach(m -> ids.addAll(m.keySet()));
        ids.addAll(nameIds);
        if (ids.isEmpty()) {
            logSearch(contextId, chain, qs.size(), vecScores, ftScores, nameIds.size(), 0,
                    degraded, minScoreOverride, embedNs, vectorNs, ftNs, 0, System.nanoTime() - t0);
            return new Outcome(List.of(), degraded, List.of());
        }

        long asmStart = System.nanoTime();
        List<Scored> scored = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Candidate c : searchRepo.candidatesByIds(ids)) {
            double bestTotal = 0;
            double bestEvidence = 0;
            int bestMatched = 0;
            for (int i = 0; i < qs.size(); i++) {
                double vec = vecScores.get(i).getOrDefault(c.memId(), 0.0);
                FtHit ft = ftScores.get(i).getOrDefault(c.memId(), FtHit.NONE);
                Fused f = fuse(c, vec, ft.fsim(), now);
                // 原问句保权（qs[0] = 调用方原始 query，normalizeQueries 保序）：变体（改写/扩展）
                // 召回的 total 按 variantFactor 折算后才参与取最大——best-max 融合对原问句/变体
                // 无偏好，高分变体会把原问句已召回的行挤出 top-K（救援与重排对冲）。
                // 折算只动排序面；evidence/matched（准入面）不折算，变体真词面交叠仍过得了门槛。
                double total = i == 0 ? f.total() : f.total() * cfg.variantFactor();
                bestTotal = Math.max(bestTotal, total);
                bestEvidence = Math.max(bestEvidence, f.evidence());
                bestMatched = Math.max(bestMatched, ft.matched());
            }
            if (c.deprecated()) {
                bestTotal *= cfg.deprecatedFactor(); // 检索靠后：deprecated 属先验，降权只影响名次不动门槛；name 精确仍越过
            }
            if (c.superseded()) {
                bestTotal *= cfg.supersededFactor(); // 同 deprecated 口径：旧值已被新值替代，降权只动名次；标注走 meta 透传（superseded_by），不加 doc 尾缀
            }
            scored.add(new Scored(c, bestTotal, bestEvidence, bestMatched, nameIds.contains(c.memId())));
        }
        // 门槛双条件（先验底分击穿 → 冷启动修正两轮定型）：证据分 ≥ min_score，或词项命中数 ≥ min_matched_terms。
        // 只卡证据（vector+fulltext），importance/freshness 先验底分不得把词面无关行抬过线；name 精确是意图性查找不受此拦。
        // matched 是 strpos 实测子串命中数，免疫填充三元组伪交叠（sim 0.016 的行 matched=0）；
        // 单独补这条是因词面路证据分封顶仅 w.fulltext（向量缺位时 dev stub / 新写入 1s 窗口），
        // 真部分交叠（2 bigram、包含率 0.25 → 证据 0.0375）够不上 min_score 会被切——冷启动复用断档。
        scored.removeIf(s -> !s.pinned
                && s.evidence() < gate
                && s.matched() < cfg.minMatchedTerms());
        scored.sort(ORDER);
        List<Hit> hits = scored.stream()
                .limit(k)
                .map(this::toHit)
                .toList();
        logSearch(contextId, chain, qs.size(), vecScores, ftScores, nameIds.size(), hits.size(),
                degraded, minScoreOverride, embedNs, vectorNs, ftNs,
                System.nanoTime() - asmStart, System.nanoTime() - t0);
        return new Outcome(hits, degraded,
                attachDomains(hits, chain, domainQuota == null ? DOMAINS_ATTACH_DEFAULT : domainQuota));
    }

    /**
     * 融合公式单点（权重见 {@link SearchProperties}），证据 / 先验分开算：
     * 证据分（vector+fulltext，与 query 相关）独扛 min_score 准入；先验分
     * （importance+freshness，与 query 无关）只参与排序。新鲜行先验底分
     * ≈0.19 会击穿任何低于它的门槛，让词面无关行全员入围并被「命中即强化」误加 δ。
     */
    private Fused fuse(Candidate c, double vectorSim, double fullText, long now) {
        SearchProperties.Weights w = cfg.weights();
        double daysSince = Math.max(0, (now - c.updatedAt()) / 86_400_000.0);
        double freshness = Math.exp(-daysSince / cfg.decayDaysFor(c.layer()));
        return new Fused(
                w.vector() * vectorSim + w.fulltext() * fullText,
                w.importance() * c.activation() + w.freshness() * freshness);
    }

    /** 融合结果：evidence 扛门槛，total（evidence+prior）扛排序。 */
    private record Fused(double evidence, double prior) {
        double total() {
            return evidence + prior;
        }
    }

    // ---------------------------------------------------------------- 候选装配

    /** 检索结果行：正文口径（头尾截断 + deprecated 尾缀 + meta 注 version），另带准入面读数（evidence/matched）。 */
    private Hit toHit(Scored s) {
        Candidate c = s.c();
        String doc = DocAbbrev.abbreviate(c.doc(), cfg.docMaxChars()); // 头尾截断（呈现层，见 DocAbbrev）
        if (c.deprecated()) {
            doc = doc + cfg.deprecatedSuffix(); // doc 标注（仅呈现层不落库）
        }
        Map<String, Object> meta = new LinkedHashMap<>(c.meta());
        meta.put("version", c.version()); // 派生字段读出注入（与 item 同口径）
        meta.put("layer", c.layer()); // 行属层透出（root 只读标记的面：/memory 渲染、客户端按层禁写）
        return new Hit(c.memId(), c.name(), c.kind(), doc, meta, s.evidence(), s.matched(),
                deriveSig(c.kind(), c.value()));
    }

    // ---------------------------------------------------------------- 观测

    /**
     * 检索观测行（兼性能面）：各路候选数、命中数、降级标记与分段耗时
     * （embed / vec / ft / asm，毫秒一位小数）。不记 q 原文——对齐审计的隐私口径。
     */
    private static void logSearch(String ctx, List<String> chain, int queries,
                                  List<Map<String, Double>> vecScores, List<Map<String, FtHit>> ftScores,
                                  int nameCand, int hits, Set<String> degraded, Double gateOverride,
                                  long embedNs, long vectorNs, long ftNs, long asmNs, long totalNs) {
        log.info("search ctx={} chain={} queries={} cand[vec={} ft={} name={}] hits={}{}{}"
                        + " ms[embed={} vec={} ft={} asm={} total={}]",
                ctx, chain.size(), queries,
                vecScores.stream().mapToInt(Map::size).sum(),
                ftScores.stream().mapToInt(Map::size).sum(),
                nameCand, hits,
                degraded.isEmpty() ? "" : " degraded=" + degraded,
                gateOverride == null ? "" : String.format(Locale.ROOT, " minScore=%.3f(req)", gateOverride),
                ms(embedNs), ms(vectorNs), ms(ftNs), ms(asmNs), ms(totalNs));
    }

    private static String ms(long ns) {
        return String.format(Locale.ROOT, "%.1f", ns / 1_000_000.0);
    }

    // ---------------------------------------------------------------- 校验与工具

    /** 兼容既有包内测试入口；实现见 SearchQueryNormalizer。 */
    static String expandQueryTerms(String q) {
        return SearchQueryNormalizer.expandQueryTerms(q);
    }

    private record Scored(Candidate c, double score, double evidence, int matched, boolean pinned) {}
}
