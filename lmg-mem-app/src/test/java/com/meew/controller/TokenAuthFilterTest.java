package com.meew.controller;

import com.meew.support.TestPg;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bearer 鉴权开启态（lmg.mem.token 有值的独立 context）：无头 / 错头 / 非 Bearer
 * 方案 401（错误体自带修法），对头 200，/actuator/health 免鉴权（探活面依赖）。
 * 不继承 AbstractPgTest：基类把共享默认 context 的鉴权钉死为关（防 shell 泄漏的
 * LMG_MEM_TOKEN 误伤全量无头调用），开启态须自带 context——数据面接线与基类
 * 同款（同一测试库；探针只读 reinforce=false，不落数据不污染他类）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"logging.file.name=", "lmg.mem.token=t-s2-auth"})
public class TokenAuthFilterTest {

    @Autowired
    protected TestRestTemplate rest;

    @DynamicPropertySource
    static void testDatasource(DynamicPropertyRegistry registry) {
        TestPg.ensureRunning();
        registry.add("spring.datasource.url", TestPg::jdbcUrl);
        registry.add("spring.datasource.username", () -> TestPg.USER);
        registry.add("spring.datasource.password", () -> TestPg.USER);
        registry.add("lmg.mem.worker.enabled", () -> "false");
        registry.add("lmg.mem.lifecycle.enabled", () -> "false");
        registry.add("lmg.mem.verbatim.gc-enabled", () -> "false");
    }

    /** 只读探针（/root 种子 context、reinforce=false 不改库状态、不强化命中）。 */
    private ResponseEntity<Map<String, Object>> probe(HttpHeaders headers) {
        return rest.exchange("/memories/search?q=x&context_id=/root&reinforce=false",
                HttpMethod.GET, new HttpEntity<>(headers),
                new ParameterizedTypeReference<Map<String, Object>>() {});
    }

    private static HttpHeaders auth(String raw) {
        HttpHeaders h = new HttpHeaders();
        h.set("Authorization", raw);
        return h;
    }

    @Test
    void missingHeaderRejectedWithFixHint() {
        ResponseEntity<Map<String, Object>> r = probe(new HttpHeaders());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat((String) r.getBody().get("error"))
                .contains("Bearer")        // 修法自带：要什么头
                .contains("LMG_MEM_TOKEN"); // 以及值从哪来
    }

    @Test
    void wrongTokenRejected() {
        assertThat(probe(auth("Bearer t-wrong")).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void nonBearerSchemeRejected() {
        // 裸值与 Basic 方案都不当 Bearer 用——协议形态不对等同无凭证
        assertThat(probe(auth("t-s2-auth")).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(probe(auth("Basic t-s2-auth")).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void correctTokenAccepted() {
        ResponseEntity<Map<String, Object>> r = probe(auth("Bearer t-s2-auth"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).containsKey("results");
    }

    @Test
    void healthExemptFromAuth() {
        // 探活免鉴权：部署面 health probe / 容器 readiness 不该因鉴权被判死
        assertThat(rest.getForEntity("/actuator/health", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
