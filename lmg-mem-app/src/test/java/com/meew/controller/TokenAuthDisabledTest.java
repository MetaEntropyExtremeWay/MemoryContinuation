package com.meew.controller;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bearer 鉴权关闭态（缺省）：Authorization 头无论带不带 / 对不对一律放行——
 * 本机直连的零配置形态（无头放行由全套件无头调用普遍覆盖，此处补显式对照）。
 * 基类已把本 context 的 lmg.mem.token 钉死为空，shell 泄漏的真值不影响本类。
 */
public class TokenAuthDisabledTest extends AbstractPgTest {

    @Test
    void authorizationHeaderIgnoredWhenTokenUnset() {
        HttpHeaders h = new HttpHeaders();
        h.set("Authorization", "Bearer t-not-a-real-token");
        ResponseEntity<Map<String, Object>> withHeader = rest.exchange(
                "/memories/search?q=x&context_id=/root&reinforce=false",
                HttpMethod.GET, new HttpEntity<>(h),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        ResponseEntity<Map<String, Object>> withoutHeader = rest.exchange(
                "/memories/search?q=x&context_id=/root&reinforce=false", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(withHeader.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(withoutHeader.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
