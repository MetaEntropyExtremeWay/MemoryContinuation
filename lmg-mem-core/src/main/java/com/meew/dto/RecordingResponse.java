package com.meew.dto;

import java.util.Map;

/** POST /memories/doc-save·skill-save 响应：{mem_id, meta:{version}}。 */
public record RecordingResponse(String mem_id, Map<String, Object> meta) {
}
