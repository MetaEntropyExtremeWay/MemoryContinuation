package com.meew.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;

import java.util.Map;

/**
 * 统一取回口 GET /memories/get 响应（唯一取回端点）：facet 缺省按条目实际 kind 自动
 * 路由——is 出 doc 面（value 恒 null 且不序列化）；defn / funcall / flow 出 value 原文
 * （频控 + 审计 + 命中强化）。facet=body 与缺省同义（显式拼写）；facet=doc 钉 doc 面
 * 纯读（任意 kind，value 同样不出）。
 */
@JsonInclude(Include.NON_NULL)
public record GetResponse(
        String mem_id,
        String context_id,
        String kind,
        String name,
        String doc,
        String value,
        String status,
        Map<String, Object> meta) {
}
