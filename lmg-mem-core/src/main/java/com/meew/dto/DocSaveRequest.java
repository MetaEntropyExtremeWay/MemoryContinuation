package com.meew.dto;

import java.util.Map;

/**
 * POST /memories/doc-save 请求体（写事实，kind=is 在端点钉死——请求面无 kind/value 字段，
 * 技能体不可能经此口进入事实 doc）。
 * meta.version 兼作乐观锁 token（可选：不传 = 直接覆盖 last-write-wins，
 * 显式传且不符当前值 = 409）；其余 meta 字段原样存取。
 */
public record DocSaveRequest(
        String context_id,
        String name,
        String doc,
        Map<String, Object> meta) {
}
