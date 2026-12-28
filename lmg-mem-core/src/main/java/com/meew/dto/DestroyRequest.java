package com.meew.dto;

/**
 * POST /memories/destroy 请求体：mem_id 或 context_id + name 二选一定位；
 * mode 默认 warn（有依赖时 409 并列 dependents），force 强制销毁。
 */
public record DestroyRequest(String mem_id, String context_id, String name, String mode) {
}
