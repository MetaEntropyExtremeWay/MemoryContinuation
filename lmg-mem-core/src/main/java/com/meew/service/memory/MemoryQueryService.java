package com.meew.service.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.exception.BadRequestException;
import com.meew.exception.NotFoundException;
import com.meew.repository.ContextRepository;
import com.meew.repository.MemoryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 记忆只读面：item / list / links。
 *
 * 只做查询与行投影，不写库、不审计、不强化；写路径仍归 MemoryService。
 * 返回本层模型，由 MemoryService 门面映射回既有 API record（HTTP 形状不变）。
 */
@Service
public class MemoryQueryService {

    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};

    private final ContextRepository contexts;
    private final MemoryRepository mems;
    private final ObjectMapper json;

    public MemoryQueryService(ContextRepository contexts, MemoryRepository mems, ObjectMapper json) {
        this.contexts = contexts;
        this.mems = mems;
        this.json = json;
    }

    public record QueryItem(String memId, String contextId, String kind, String name,
                            String doc, String status, Map<String, Object> meta) {}

    public record QueryListResult(long total, List<QueryItem> items) {}

    public record QueryLinkItem(String memId, String contextId, String kind, String name,
                                String doc, String status) {}

    public record QueryLinksResult(String memId, String contextId, String kind, String name,
                                   List<QueryLinkItem> dependencies, List<QueryLinkItem> dependents) {}

    @Transactional(readOnly = true)
    public QueryItem item(String memId, String contextId, String name) {
        List<Map<String, Object>> rows = List.of();
        if (memId != null && !memId.isBlank()) {
            rows = mems.itemRowById(memId);
        } else if (contextId != null && !contextId.isBlank() && name != null && !name.isBlank()) {
            // 按名取走链闭包、就近遮蔽（session 同名优先 project / root）。
            for (String cid : contexts.chainIds(contextId)) {
                rows = mems.itemRowByName(cid, name);
                if (!rows.isEmpty()) break;
            }
        } else {
            throw new BadRequestException("item requires mem_id, or context_id + name");
        }
        if (rows.isEmpty()) {
            throw new NotFoundException("memory not found");
        }
        return mapItem(rows.get(0));
    }

    private QueryItem mapItem(Map<String, Object> r) {
        Map<String, Object> m = fromJson((String) r.get("meta_json"));
        m.put("version", ((Number) r.get("version")).intValue()); // 派生字段读出注入
        Object layer = r.get("layer"); // 行属层透出（读面 meta.layer，同 search/load 的 toHit 口径）；查询未带该列（list 面）或缺行 → 不注入
        if (layer != null) m.put("layer", layer);
        return new QueryItem((String) r.get("mem_id"), (String) r.get("context_id"), (String) r.get("kind"),
                (String) r.get("name"), (String) r.get("doc"), (String) r.get("status"), m);
    }

    @Transactional(readOnly = true)
    public QueryListResult list(String contextId, String kind, String status,
                                boolean includeChain, int limit, int offset) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if (kind != null && !MemoryKinds.KINDS.contains(kind)) {
            throw new BadRequestException("kind must be one of is/defn/funcall/flow");
        }
        if (status != null && !MemoryKinds.STATUSES.contains(status)) {
            throw new BadRequestException("status must be one of active/archived/destroyed");
        }
        if (limit < 1 || limit > 200) {
            throw new BadRequestException("limit must be 1..200");
        }
        if (offset < 0) {
            throw new BadRequestException("offset must be >= 0");
        }
        List<String> chain = contexts.chainIds(contextId);
        List<String> scope = includeChain ? chain : List.of(contextId);
        long total = mems.countBy(scope, kind, status);
        List<QueryItem> items = mems.listBy(scope, kind, status, limit, offset).stream()
                .map(this::mapItem).toList();
        return new QueryListResult(total, items);
    }

    @Transactional(readOnly = true)
    public QueryLinksResult links(String memId, String contextId, String name) {
        List<Map<String, Object>> rows;
        if (memId != null && !memId.isBlank()) {
            rows = mems.itemRowById(memId);
        } else if (contextId != null && !contextId.isBlank() && name != null && !name.isBlank()) {
            rows = mems.itemRowByName(contextId, name);
        } else {
            throw new BadRequestException("links requires mem_id, or context_id + name");
        }
        if (rows.isEmpty() || "destroyed".equals(rows.get(0).get("status"))) {
            throw new NotFoundException("memory not found");
        }
        Map<String, Object> row = rows.get(0);
        String id = (String) row.get("mem_id");
        List<String> depIds = stringList(fromJson((String) row.get("meta_json")).get("links"));
        return new QueryLinksResult(id, (String) row.get("context_id"), (String) row.get("kind"),
                (String) row.get("name"), summarize(depIds), summarize(mems.dependentIds(id)));
    }

    private List<QueryLinkItem> summarize(List<String> ids) {
        return mems.rowsByIds(ids).stream()
                .map(r -> new QueryLinkItem((String) r.get("mem_id"), (String) r.get("context_id"),
                        (String) r.get("kind"), (String) r.get("name"), (String) r.get("doc"),
                        (String) r.get("status")))
                .toList();
    }

    private static List<String> stringList(Object o) {
        if (!(o instanceof List<?> l)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object x : l) {
            if (x instanceof String s && !s.isBlank()) {
                out.add(s);
            }
        }
        return out;
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s, META_TYPE);
        } catch (Exception e) {
            throw new IllegalStateException("stored meta is not valid JSON", e);
        }
    }
}
