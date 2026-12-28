package com.meew.dto;

/**
 * contexts 节点响应（create / get 共用；chain 端点为其列表）。
 * created_at 为 epoch 毫秒（服务器生成）。
 */
public record ContextResponse(
        String context_id,
        String parent_id,
        String layer,
        String label,
        long created_at) {
}
