package com.meew.dto;

import java.util.List;
import java.util.Map;

/** GET /scheds 响应：任务清单（定义 + 运行时状态一次出；meta 注入 version 供租约 CAS 读面）。 */
public record SchedListResponse(long total, List<Item> items) {

    /** 清单行：task_id = 条目 mem_id（全局唯一；name 人读可重名）。无 value（同 item/list 白名单口径）；
     *  body_kind / flow_name / flow_bind / flow_fallback 是只读派生摘要，供管理面展示三态。 */
    public record Item(String task_id, String context_id, String kind, String name,
                       String doc, Map<String, Object> meta,
                       String body_kind, String flow_name, String flow_bind, boolean flow_fallback) {
    }
}
