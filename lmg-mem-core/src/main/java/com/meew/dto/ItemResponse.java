package com.meew.dto;

import java.util.Map;

/** GET /memories/list 条目行（get 的 doc 面同形）：元信息 + meta（version 已注入）。硬保证无 value 字段。 */
public record ItemResponse(
        String mem_id,
        String context_id,
        String kind,
        String name,
        String doc,
        String status,
        Map<String, Object> meta) {
}
