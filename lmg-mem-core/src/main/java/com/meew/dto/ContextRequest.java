package com.meew.dto;

/**
 * POST /contexts 请求体。context_id / parent_id / layer 必填
 * （root 层不可建——根是种子节点）；label 可选（人类可读名）。
 */
public record ContextRequest(
        String context_id,
        String parent_id,
        String layer,
        String label) {
}
