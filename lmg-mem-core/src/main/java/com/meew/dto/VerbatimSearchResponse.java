package com.meew.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * verbatim 检索 / 时间序读面共用响应：hits 全字段白名单（vb_id / context_id /
 * seq / ts / turn_role / text / meta / score / matched）——原文全文不截断
 * （注入预算归客户端管），物理列（emb_status / emb_model / created_at）不出域层。
 *
 * score / matched：证据分（两路更优）/ 词项命中数，检索命中常态外带（强弱命中
 * 可辨）；recent 路无 query 语义恒 null（NON_NULL 序列化省略）。
 *
 * degraded：同条目面口径（vector-embed / vector-sql），空集 = 两路齐走；recent 恒空集。
 *
 * clusters：同团附带块（命中行 meta.engram 团号的同团原文行，纯呈现层）——纪律
 * 同条目面（不参与准入、命中序去重、已在命中列表的成员不重附、配额截断）；
 * **缺省 0=关**，消费方显式传参开启。search 恒带该字段（[] = 无可附或未开），
 * recent 恒空表。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VerbatimSearchResponse(List<VerbatimHitResponse> results, Set<String> degraded,
                                     List<ClusterAttachResponse> clusters) {

    /** 两参兼容构造（recent 等非 query 读路径：无附带）。 */
    public VerbatimSearchResponse(List<VerbatimHitResponse> results, Set<String> degraded) {
        this(results, degraded, List.of());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VerbatimHitResponse(String vb_id, String context_id, int seq, long ts,
                                      String turn_role, String text, Map<String, Object> meta,
                                      Double score, Integer matched) {}

    /** 同团附带行：cluster = 团号（meta.engram），docs = 成员原文行（呈现拼接归调用方）。 */
    public record ClusterAttachResponse(String cluster, List<String> docs) {}
}
