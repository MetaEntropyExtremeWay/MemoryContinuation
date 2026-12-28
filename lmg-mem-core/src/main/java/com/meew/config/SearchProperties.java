package com.meew.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * search 融合参数（缺省与 env 覆盖见 application.yml）。
 *
 * finalScore = w.vector×vectorSim + w.fulltext×fullText + w.importance×importance + w.freshness×freshness
 * importance = meta.activation（缺省 0.6；由命中强化 / 衰减 job 维护）
 * freshness = exp(-daysSince(updated_at) / decayDays[记忆直属 context 的 layer])
 *   —— updated_at 即最后触碰（命中强化同样 bump 它）。
 * min_score 只卡「证据分」（w.vector×vectorSim + w.fulltext×fullText，与 query 相关），
 * importance/freshness 属先验只参与排序（新鲜行先验底分 ≈0.19，门槛卡全分
 * 时任何低于它的 min_score 都形同虚设，词面无关行全员入围并被命中强化）。
 * 准入是双条件（满足其一）：证据分 ≥ min_score，或全文路词项命中数 ≥ min_matched_terms
 * （strpos 实测子串命中，免疫填充三元组伪交叠）——词面路证据分封顶仅 w.fulltext，
 * 向量缺位（stub / 新写入索引窗口）时真部分交叠（2 bigram、包含率 0.25 → 证据
 * ≈0.04）够不上 min_score，靠命中数补准入，否则冷启动（刚固化即改写复述）召回断档。
 * deprecated 记忆 finalScore 与 load-context 评分再乘 deprecatedFactor（检索靠后）；
 * Hit 的 doc 追加 deprecatedSuffix 标注（仅呈现层，不落库）。
 * superseded（meta.superseded_by 非空——旧值已被新值替代）同口径再乘 supersededFactor；
 * 不加 doc 尾缀：meta 透传即标注信号，呈现面自读 superseded_by。
 * 多 query 融合取最高分时 q[0]（原问句）保权：变体（改写/扩展 query）召回的 total
 * 按 variantFactor 折算后参与取最大——best-max 融合对原问句/变体无偏好，高分变体
 * 会把原问句已召回的行挤出 top-K（救援与重排对冲）。折算只动排序面；evidence/matched
 * （准入面）不折算，变体独有命中仍可进榜。1 = 变体与原问句同权（关闭保权）。
 * ambientTopk：load-context 恒注入区（is@非 session 层）预算，缺省见 application.yml、
 * 0 = 关（ambient 区整体不注入——注入档强化与审计面随之零；负值回落缺省）——溢出行
 * 不预注入、search 仍可达。请求可选覆盖（ambient_topk：客户端可设，服务端缺省）。
 * 不得超过 topk-max：缺省值在每次请求里按 topk-max 校验，超了等于每个请求都被拒，
 * 所以装配时直接拒启。
 */
@ConfigurationProperties(prefix = "lmg.mem.search")
public record SearchProperties(
        Weights weights,
        int topkDefault,
        int topkMax,
        int ambientTopk,
        int candidateMultiplier,
        double minScore,
        int minMatchedTerms,
        int docMaxChars,
        Double variantFactor,
        Double deprecatedFactor,
        Double supersededFactor,
        String deprecatedSuffix,
        Map<String, Integer> decayDays) {

    public record Weights(double vector, double fulltext, double importance, double freshness) {}

    public SearchProperties {
        if (weights == null) {
            weights = new Weights(0.60, 0.15, 0.15, 0.10);
        }
        if (topkDefault <= 0) {
            topkDefault = 8;
        }
        if (topkMax <= 0) {
            topkMax = 32;
        }
        if (ambientTopk < 0) {
            ambientTopk = 10; // 恒注入区预算（load-context ambient 区）：服务端缺省（与 application.yml 同值），请求 ambient_topk 可覆盖；0 = 关
        }
        if (ambientTopk > topkMax) {
            throw new IllegalArgumentException(
                    "lmg.mem.search.ambient-topk (" + ambientTopk + ") must be <= topk-max (" + topkMax
                            + "): lower ambient-topk, or raise topk-max");
        }
        if (candidateMultiplier <= 0) {
            candidateMultiplier = 4;
        }
        if (minScore < 0) {
            minScore = 0.05;
        }
        if (minMatchedTerms < 0) {
            minMatchedTerms = 2; // 0 = 关闭命中数准入（纯证据分门槛）
        }
        if (docMaxChars <= 0) {
            docMaxChars = 512;
        }
        if (variantFactor == null || variantFactor <= 0 || variantFactor > 1) {
            variantFactor = 0.9; // 1 = 关闭（变体与原问句同权）
        }
        if (deprecatedFactor == null || deprecatedFactor < 0) {
            deprecatedFactor = 0.5; // 1 = 不降权；0 = 经 min_score 硬淘汰（name 精确仍越过）
        }
        if (supersededFactor == null || supersededFactor < 0) {
            supersededFactor = 0.5; // 同 deprecated 口径与档位起步；1 = 不降权
        }
        if (deprecatedSuffix == null || deprecatedSuffix.isBlank()) {
            deprecatedSuffix = "（可能失效）";
        }
        if (decayDays == null) {
            decayDays = Map.of("session", 3, "project", 30, "root", 365, "default", 30);
        }
    }

    /** 未知 layer 的衰减天数回落值。 */
    public int decayDaysFor(String layer) {
        return decayDays.getOrDefault(layer, decayDays.getOrDefault("default", 30));
    }
}
