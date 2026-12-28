package com.meew.dto;

import java.util.List;
import java.util.Map;

/**
 * POST /verbatim/bulk 请求体（原文层追加写，零 LLM 直存）。
 * rows[].turn_role ∈ user|assistant；text = user 原话 / assistant text 块正文；
 * meta 原样存取（工具组 / 聚团团号 engram 等挂靠位）；ts 可选（缺省服务端时钟）。
 */
public record VerbatimBulkRequest(
        String context_id,
        List<Row> rows) {

    /** 单行（服务端赋 seq，请求面无 seq 字段——续接序不容客户端插值）。 */
    public record Row(
            String turn_role,
            String text,
            Long ts,
            Map<String, Object> meta) {}
}
