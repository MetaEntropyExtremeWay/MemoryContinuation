package com.meew.dto;

import com.meew.service.CloseoutEventService;

import java.util.Map;

/** GET /lifecycle/closeout-events/last-result 行：未回放的终态事件（take 语义，
 *  取走即落 delivered_at——一次一回放）。failed 行同取（失败如实播报）。 */
public record CloseoutResultResponse(long event_id, String context_id, String project_id, String status,
                                     Map<String, Object> result, long consumed_at, long created_at) {

    public static CloseoutResultResponse from(CloseoutEventService.ResultItem r) {
        return new CloseoutResultResponse(r.eventId(), r.contextId(), r.projectId(), r.status(),
                r.result(), r.consumedAt(), r.createdAt());
    }
}
