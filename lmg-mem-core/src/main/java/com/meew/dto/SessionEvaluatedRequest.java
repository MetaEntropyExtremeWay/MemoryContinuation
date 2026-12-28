package com.meew.dto;

/** POST /lifecycle/session-evaluated 请求体：收尾评估完成的 session context。 */
public record SessionEvaluatedRequest(String context_id) {}
