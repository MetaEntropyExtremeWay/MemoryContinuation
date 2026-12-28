package com.meew.service;

import com.meew.exception.BadRequestException;
import com.meew.repository.ContextRepository;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 内部删除（无 HTTP 口）的集成测试：子树硬删引用行全清（memories_vec → outbox →
 * memories → verbatim_outbox → memories_verbatim〔verbatim_vec 级联〕→ contexts，
 * 含后代层）、幂等重删全零、root 层拒删。探针 context/mem 名仅本类使用
 * （测试库每轮重建）。
 */
public class ContextDeleteTest extends AbstractPgTest {

    @Autowired
    ContextService contexts;
    @Autowired
    IndexingService indexing;
    @Autowired
    JdbcTemplate db;

    private ResponseEntity<Map<String, Object>> docSave(String ctx, String name) {
        Map<String, Object> body = new HashMap<>();
        body.put("context_id", ctx);
        body.put("name", name);
        body.put("doc", "context delete probe");
        return rest.exchange("/memories/doc-save", HttpMethod.POST, new HttpEntity<>(body),
                new ParameterizedTypeReference<Map<String, Object>>() {});
    }

    private void createContext(String id, String parent, String layer) {
        contexts.create(id, parent, layer, "delete probe");
    }

    @Test
    void deletesSubtreeWithAllReferencedRows() {
        createContext("/s-del-p", "/root", "project");
        createContext("/s-del-s", "/s-del-p", "session");

        String[] memIds = new String[3];
        memIds[0] = (String) docSave("/s-del-s", "del-a").getBody().get("mem_id");
        memIds[1] = (String) docSave("/s-del-s", "del-b").getBody().get("mem_id");
        memIds[2] = (String) docSave("/s-del-p", "del-c").getBody().get("mem_id");

        indexing.processBatch(100); // stub 索引 → 向量行落库、outbox 转 done
        int outboxRows = count(memIds, "outbox_event");
        int vecRows = count(memIds, "memories_vec");
        assertThat(vecRows).isEqualTo(3);

        ContextRepository.SubtreeCounts c = contexts.deleteContextTree("/s-del-p");
        assertThat(c.contexts()).isEqualTo(2);  // project + session
        assertThat(c.memories()).isEqualTo(3);
        assertThat(c.vectors()).isEqualTo(3);
        assertThat(c.outboxes()).isEqualTo(outboxRows);

        assertThat(db.queryForObject(
                "SELECT count(*) FROM contexts WHERE context_id IN ('/s-del-p','/s-del-s')", Integer.class))
                .isZero();
        assertThat(count(memIds, "memories")).isZero();
        assertThat(count(memIds, "memories_vec")).isZero();
        assertThat(count(memIds, "outbox_event")).isZero();

        // 幂等：重删同根返回全零
        ContextRepository.SubtreeCounts again = contexts.deleteContextTree("/s-del-p");
        assertThat(again.contexts()).isZero();
        assertThat(again.memories()).isZero();
        assertThat(again.vectors()).isZero();
    }

    @Test
    void rootIsRefused() {
        assertThatThrownBy(() -> contexts.deleteContextTree("/root"))
                .isInstanceOf(BadRequestException.class);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM contexts WHERE context_id = '/root'", Integer.class)).isEqualTo(1);
    }

    /** 原文层三表随子树清除：verbatim_outbox 先清、行后删、verbatim_vec 经 FK 级联——
     *  补清前原文行成孤儿、死信继续索引无主行。 */
    @Test
    void deletesVerbatimRowsInSubtree() {
        createContext("/s-del-vp", "/root", "project");
        createContext("/s-del-vs", "/s-del-vp", "session");

        Map<String, Object> resp = rest.postForObject("/verbatim/bulk", Map.of(
                "context_id", "/s-del-vs",
                "rows", java.util.List.of(
                        Map.of("turn_role", "user", "text", "子树删除探针行甲"),
                        Map.of("turn_role", "assistant", "text", "子树删除探针行乙"))),
                Map.class);
        @SuppressWarnings("unchecked")
        java.util.List<String> vbIds = (java.util.List<String>) resp.get("vb_ids");
        assertThat(vbIds).hasSize(2);

        indexing.processBatch(100); // stub 向量化 → verbatim_vec 行落库
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_vec WHERE vb_id IN (?, ?)", Integer.class,
                vbIds.get(0), vbIds.get(1))).isEqualTo(2);

        ContextRepository.SubtreeCounts c = contexts.deleteContextTree("/s-del-vp");
        assertThat(c.verbatims()).isEqualTo(2);
        assertThat(c.verbatimOutboxes()).isEqualTo(2);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_verbatim WHERE vb_id IN (?, ?)", Integer.class,
                vbIds.get(0), vbIds.get(1))).isZero();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_outbox WHERE vb_id IN (?, ?)", Integer.class,
                vbIds.get(0), vbIds.get(1))).isZero();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_vec WHERE vb_id IN (?, ?)", Integer.class,
                vbIds.get(0), vbIds.get(1))).isZero(); // FK 级联

        // 幂等：重删全零（含 verbatim 面）
        ContextRepository.SubtreeCounts again = contexts.deleteContextTree("/s-del-vp");
        assertThat(again.verbatims()).isZero();
        assertThat(again.verbatimOutboxes()).isZero();
    }

    private int count(String[] memIds, String table) {
        String placeholders = String.join(",", java.util.Collections.nCopies(memIds.length, "?"));
        Integer n = db.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE mem_id IN (" + placeholders + ")",
                Integer.class, (Object[]) memIds);
        return n == null ? 0 : n;
    }
}
