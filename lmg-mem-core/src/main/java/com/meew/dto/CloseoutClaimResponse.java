package com.meew.dto;

import com.meew.service.CloseoutEventService;

import java.util.Map;

/** GET /lifecycle/closeout-events/next 应答：payload 已还原为对象（消费端注入评估）。 */
public record CloseoutClaimResponse(long event_id, String context_id, String project_id,
                                    Map<String, Object> payload, int attempts,
                                    long claimed_at, long created_at) {

    public static CloseoutClaimResponse from(CloseoutEventService.Claimed c) {
        return new CloseoutClaimResponse(c.eventId(), c.contextId(), c.projectId(), c.payload(),
                c.attempts(), c.claimedAt(), c.createdAt());
    }
}
