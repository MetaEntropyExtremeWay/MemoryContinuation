package com.meew.dto;

import com.meew.service.CloseoutEventService;

/** 入队 / 落定应答：event_id 即退出侧回执（一发即走的全部应答面）。 */
public record CloseoutEventResponse(long event_id, String context_id, String project_id, long created_at) {

    public static CloseoutEventResponse from(CloseoutEventService.Enqueued e) {
        return new CloseoutEventResponse(e.eventId(), e.contextId(), e.projectId(), e.createdAt());
    }
}
