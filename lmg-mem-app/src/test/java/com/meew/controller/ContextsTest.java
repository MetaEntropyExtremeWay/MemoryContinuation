package com.meew.controller;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * contexts 树管理集成测试：幂等创建（判等 = parent + layer，label 不判等、
 * 差异静默保持既有值）。结构性单根：root 层拒建 + parent 必填必在；
 * 未知 context 与 recording / search 同口径 400。
 */
public class ContextsTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    private ResponseEntity<Map<String, Object>> post(String id, String parent, String layer, String label) {
        Map<String, Object> body = new HashMap<>();
        body.put("context_id", id);
        if (parent != null) {
            body.put("parent_id", parent);
        }
        if (layer != null) {
            body.put("layer", layer);
        }
        if (label != null) {
            body.put("label", label);
        }
        return rest.exchange("/contexts", HttpMethod.POST, new HttpEntity<>(body),
                new ParameterizedTypeReference<Map<String, Object>>() {});
    }

    private ResponseEntity<Map<String, Object>> get(String path, Object... vars) {
        return rest.exchange(path, HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, vars);
    }

    // ---------------------------------------------------------------- 创建

    @Test
    void createReturnsNode() {
        ResponseEntity<Map<String, Object>> resp = post("/s6-create", "/root", "project", "six create probe");
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED); // 新建 201
        assertThat(resp.getBody()).containsEntry("context_id", "/s6-create")
                .containsEntry("parent_id", "/root")
                .containsEntry("layer", "project")
                .containsEntry("label", "six create probe");
        assertThat(((Number) resp.getBody().get("created_at")).longValue()).isPositive(); // 服务器生成
    }

    @Test
    void idempotentOnSameShape() {
        ResponseEntity<Map<String, Object>> first = post("/s6-idem", "/root", "project", "v1");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // 同 parent+layer、label 不同：幂等命中返回既有节点原样（label 不判等、不更新）
        ResponseEntity<Map<String, Object>> second = post("/s6-idem", "/root", "project", "v2");
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK); // 200，非再建
        assertThat(second.getBody()).containsEntry("label", "v1")
                .containsEntry("created_at", first.getBody().get("created_at"));
        Integer rows = db.queryForObject(
                "SELECT COUNT(*) FROM contexts WHERE context_id = '/s6-idem'", Integer.class);
        assertThat(rows).isEqualTo(1); // 库中仍一行
    }

    @Test
    void conflictOnDifferentShape() {
        post("/s6-conf", "/root", "project", null);
        ResponseEntity<Map<String, Object>> resp = post("/s6-conf", "/root", "session", null);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(resp.getBody()).containsKey("error");
    }

    @Test
    void validatesCreate() {
        assertThat(post("/s6-v1", "/no-such-parent", "project", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // parent 不存在（与 recording 未知 context 同口径）
        assertThat(post("/s6-v2", "/root", "workbench", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // layer 非白名单
        assertThat(post("/s6-v3", "/root", "root", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // 根是种子节点，API 不建根
        assertThat(post(null, "/root", "project", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // 缺 context_id
        assertThat(post("/s6-v5", null, "project", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // 缺 parent（结构性单根）
    }

    // ---------------------------------------------------------------- 联动与种子

    @Test
    @SuppressWarnings("unchecked")
    void interopWithWriteAndLoadPath() {
        // 链顶直插库（API 不建根）：恒注入区只有本测试的行——挂在 /root 下会被别的测试留在
        // root 层的 is 行挤出缺省区宽（root 层排在前）
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) "
                + "VALUES ('/s6-mix-top', NULL, 'org', '', 0) ON CONFLICT (context_id) DO NOTHING");
        post("/s6-mix", "/s6-mix-top", "project", null); // API 建的 context 即刻可写可读
        rest.postForEntity("/memories/doc-save", Map.of(
                "context_id", "/s6-mix", "kind", "is", "name", "s6-mix-probe",
                "doc", "interop probe on api-created context"), Map.class);
        ResponseEntity<Map<String, Object>> loaded = get("/memories/load-context?context_id={c}", "/s6-mix");
        List<String> names = new ArrayList<>();
        for (String zone : new String[] {"results", "ambient"}) {
            ((List<Map<String, Object>>) (List<?>) loaded.getBody().get(zone))
                    .forEach(r -> names.add((String) r.get("name")));
        }
        assertThat(names).contains("s6-mix-probe");
    }

    @Test
    void rootSeedIsPresent() { // 节点查询端点已退役：种子行直查库（结构不变量 = 根的 parent 专属 NULL）
        Map<String, Object> root = db.queryForMap(
                "SELECT context_id, parent_id, layer FROM contexts WHERE context_id = '/root'");
        assertThat(root).containsEntry("layer", "root");
        assertThat(root.get("parent_id")).isNull();
    }
}
