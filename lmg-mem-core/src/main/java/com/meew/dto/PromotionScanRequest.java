package com.meew.dto;

/** POST /lifecycle/promotion-scan 请求体：context_id（session 层）。 */
public record PromotionScanRequest(String context_id) {}
