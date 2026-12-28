package com.meew.dto;

/** POST /lifecycle/session-evaluated 响应：幂等打标后生效的评估时间（epoch 毫秒）。 */
public record SessionEvaluatedResponse(String context_id, long evaluated_at) {}
