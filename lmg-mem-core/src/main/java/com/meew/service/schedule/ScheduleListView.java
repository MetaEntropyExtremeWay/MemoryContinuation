package com.meew.service.schedule;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.exception.BadRequestException;
import com.meew.repository.MemoryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * /scheds 清单读面：过滤校验、行投影、任务体展示字段（bodyKind / flowName / flowBind）。
 *
 * 只读查询；写面校验、运行时补丁与依赖边仍在 ScheduleService 及其后续拆分。
 */
@Service
public class ScheduleListView {

    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};
    private static final Pattern BODY_KIND = Pattern.compile("^\\s*\\(\\s*(funcall|intent|flowcall)\\b");
    private static final Pattern FLOW_NAME = Pattern.compile("^\\s*\\(\\s*flowcall\\s+'?([^\\s)]+)");
    private static final Pattern BIND_SLOT = Pattern.compile("\\(([^\\s()]+)\\s");

    private final MemoryRepository mems;
    private final ObjectMapper json;

    public ScheduleListView(MemoryRepository mems, ObjectMapper json) {
        this.mems = mems;
        this.json = json;
    }

    public record ViewItem(String taskId, String contextId, String kind, String name,
                           String doc, Map<String, Object> meta,
                           String bodyKind, String flowName, String flowBind, boolean flowFallback) {}

    public record ViewListResult(long total, List<ViewItem> items) {}

    @Transactional(readOnly = true)
    public ViewListResult listScheds(String status, String name, String type, String contextId, int limit, int offset) {
        if (status != null && !status.isBlank() && !ScheduleValues.TASK_STATUSES.contains(status)) {
            throw new BadRequestException("status must be one of armed/fired/running/done/failed/suspended");
        }
        if (type != null && !type.isBlank() && !ScheduleValues.SCHEDULE_TYPES.contains(type)) {
            throw new BadRequestException("type must be one of cron/at/every");
        }
        long total = mems.countScheds(status, name, type, contextId);
        List<ViewItem> items = mems.schedRows(status, name, type, contextId, limit, offset).stream()
                .map(r -> {
                    Map<String, Object> m = fromJson((String) r.get("meta_json"));
                    m.put("version", ((Number) r.get("version")).intValue()); // 派生字段读出注入（item/list 同口径）
                    String value = (String) r.get("value");
                    return new ViewItem((String) r.get("mem_id"), (String) r.get("context_id"),
                            (String) r.get("kind"), (String) r.get("name"), (String) r.get("doc"), m,
                            bodyKind(value), flowName(value), flowBind(value),
                            value != null && value.contains("#:fallback"));
                }).toList();
        return new ViewListResult(total, items);
    }

    private static String bodyKind(String value) {
        if (value == null) return null;
        Matcher m = BODY_KIND.matcher(value);
        return m.find() ? m.group(1) : null;
    }

    private static String flowName(String value) {
        if (value == null) return null;
        Matcher m = FLOW_NAME.matcher(value);
        return m.find() ? m.group(1) : null;
    }

    /** #:bind ((槽 值)…) 的槽名摘录（只读展示；value 原文不出 /scheds）。 */
    private static String flowBind(String value) {
        if (value == null) return null;
        int idx = value.indexOf("#:bind");
        if (idx < 0) return null;
        int start = value.indexOf("((", idx);
        if (start < 0) return null;
        int depth = 0;
        int end = -1;
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) { end = i; break; }
        }
        if (end < 0) return null;
        Matcher m = BIND_SLOT.matcher(value.substring(start, end + 1));
        List<String> slots = new ArrayList<>();
        while (m.find()) slots.add(m.group(1));
        return slots.isEmpty() ? null : String.join(",", slots);
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
