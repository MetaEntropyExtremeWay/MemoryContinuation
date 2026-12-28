package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** item 端点：元信息查询，接口层硬保证不泄 value；meta 派生字段注入。 */
public class ItemTest extends AbstractPgTest {

    private String rec(String name, Map<String, Object> meta) {
        Map<String, Object> body = Map.of(
                "context_id", "/root", "kind", "is", "name", name, "doc", "doc of " + name);
        Map<String, Object> full = meta == null ? body
                : new java.util.HashMap<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", name, "doc", "doc of " + name,
                        "meta", meta));
        @SuppressWarnings("unchecked")
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/doc-save", full, Map.class);
        return (String) resp.get("mem_id");
    }

    @Test
    @SuppressWarnings("unchecked")
    void itemByMemIdHidesValue() {
        String id = rec("i-alpha", null);
        ResponseEntity<Map<String, Object>> r = rest.exchange("/memories/get?mem_id=" + id + "&facet=doc",
                HttpMethod.GET, null, new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = r.getBody();
        assertThat(body).isNotNull();
        assertThat(body).doesNotContainKey("value"); // value 出口仅统一 get 口（body 路由与 facet=body 派发面）
        assertThat(body.get("mem_id")).isEqualTo(id);
        assertThat(body.get("context_id")).isEqualTo("/root");
        assertThat(body.get("kind")).isEqualTo("is");
        assertThat(body.get("name")).isEqualTo("i-alpha");
        assertThat(body.get("status")).isEqualTo("active");
        Map<String, Object> meta = (Map<String, Object>) body.get("meta");
        assertThat(meta.get("version")).isEqualTo(1); // 物理 version 注回 meta
    }

    @Test
    void itemByContextAndName() {
        rec("i-beta", null);
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=/root&name=i-beta&facet=doc", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("name")).isEqualTo("i-beta");
        assertThat(r.getBody()).doesNotContainKey("value");
    }

    @Test
    @SuppressWarnings("unchecked")
    void metaPassthroughAndVersionOverwrite() {
        rec("i-meta", Map.of("trust", 0.9, "keywords", List.of("a", "b"), "version", 7));
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=/root&name=i-meta&facet=doc", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        Map<String, Object> meta = (Map<String, Object>) r.getBody().get("meta");
        assertThat(meta.get("trust")).isEqualTo(0.9);
        assertThat((List<String>) meta.get("keywords")).containsExactly("a", "b");
        assertThat(meta.get("version")).isEqualTo(1); // 客户端塞的 version 不生效
    }

    @Test
    void itemNotFoundAndMissingParams() {
        ResponseEntity<Map<String, Object>> r404 = rest.exchange("/memories/get?mem_id=nope&facet=doc",
                HttpMethod.GET, null, new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r404.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((String) r404.getBody().get("error")).isNotBlank();

        ResponseEntity<Map<String, Object>> r400 = rest.exchange("/memories/get?facet=doc",
                HttpMethod.GET, null, new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r400.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
