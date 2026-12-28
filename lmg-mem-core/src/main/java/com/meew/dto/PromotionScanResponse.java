package com.meew.dto;

import com.meew.service.LifecycleService;

import java.util.List;
import java.util.Map;

/** POST /lifecycle/promotion-scan 响应：生效阈值 + 候选清单（doc 全文，供收尾批量评估）。 */
public record PromotionScanResponse(String context_id, String layer, double threshold,
                                    List<Candidate> candidates) {

    /** 白名单同 search 命中行；meta 为库内原样（含 activation），不注入派生字段。 */
    public record Candidate(String mem_id, String name, String kind, String doc,
                            double activation, Map<String, Object> meta) {}

    public static PromotionScanResponse from(LifecycleService.PromotionScanResult r) {
        return new PromotionScanResponse(r.contextId(), r.layer(), r.threshold(), r.candidates().stream()
                .map(c -> new Candidate(c.memId(), c.name(), c.kind(), c.doc(), c.activation(), c.meta()))
                .toList());
    }
}
