package com.meew.dto;

import java.util.List;

/** POST /verbatim/bulk 响应：落库行数与各行 vb_id（行序 = 请求序，seq 递增）。 */
public record VerbatimBulkResponse(
        int written,
        List<String> vb_ids) {}
