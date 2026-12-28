package com.meew.dto;

import com.meew.service.LifecycleService;

/** GET /lifecycle/unevaluated-sessions 行：遗留未评估 session（有 active 记忆且未打标）。 */
public record UnevaluatedSessionResponse(String context_id, String label, long created_at, int memories) {

    public static UnevaluatedSessionResponse from(LifecycleService.UnevaluatedSession s) {
        return new UnevaluatedSessionResponse(s.contextId(), s.label(), s.createdAt(), s.memories());
    }
}
