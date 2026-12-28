package com.meew.dto;

import java.util.Map;

/**
 * POST /memories/skill-save 请求体（写技能体，kind=defn|funcall 在端点限定、缺省 defn）。
 * meta.version 兼作乐观锁 token（可选：不传 = 直接覆盖 last-write-wins，
 * 显式传且不符当前值 = 409）；其余 meta 字段原样存取。
 */
public record SkillSaveRequest(
        String context_id,
        String name,
        String value,
        String doc,
        String kind,
        Map<String, Object> meta) {
}
