package com.meew.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.meew.service.LifecycleService;

import java.util.List;

/** POST /lifecycle/promote 响应：逐条结果（promoted / skipped / review）。 */
public record PromoteResponse(String target, List<Item> results) {

    /** new_mem_id 仅 promoted 有、reason 仅 skipped 有、review_id 仅 review 有——NON_NULL 抹平。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(String mem_id, String name, String kind, String status,
                       String new_mem_id, String reason, Long review_id) {}

    public static PromoteResponse from(LifecycleService.PromoteResult r) {
        return new PromoteResponse(r.target(), r.items().stream()
                .map(i -> new Item(i.memId(), i.name(), i.kind(), i.status(), i.newMemId(), i.reason(), i.reviewId()))
                .toList());
    }
}
