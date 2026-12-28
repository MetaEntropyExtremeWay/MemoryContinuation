package com.meew.controller;

import com.meew.exception.ForbiddenException;
import com.meew.spi.AccessPolicy;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AccessPolicy 挂钩面集成测试：以选择性拒绝的策略替换缺省全放行（独立 Spring
 * context，对齐 TokenAuthFilterTest 的先例），证明挂钩点真实生效且读 / 写两轴
 * 独立——写拒绝只挡写路径（同 context 的读照常），读拒绝在定位后拦 get（先于
 * kind 校验，不泄露存在性）。缺省全放行的等价性由其余全部测试覆盖。
 */
public class AccessPolicyHookTest extends AbstractPgTest {

    private static final String DENY_WRITE = "/s-policy-w";
    private static final String DENY_READ = "/s-policy-r";

    @TestConfiguration
    static class SelectivePolicy {
        @Bean
        AccessPolicy accessPolicy() {
            return new AccessPolicy() {
                @Override
                public void checkRead(String contextId) {
                    if (DENY_READ.equals(contextId)) {
                        throw new ForbiddenException("read denied by policy");
                    }
                }

                @Override
                public void checkWrite(String contextId) {
                    if (DENY_WRITE.equals(contextId)) {
                        throw new ForbiddenException("write denied by policy");
                    }
                }

                @Override
                public Set<String> visibleContexts() {
                    return Set.of();
                }
            };
        }
    }

    private ResponseEntity<Map<String, Object>> post(String path, Map<String, Object> body) {
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body),
                new ParameterizedTypeReference<Map<String, Object>>() {});
    }

    private ResponseEntity<Map<String, Object>> get(String path, Object... vars) {
        return rest.exchange(path, HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, vars);
    }

    private Map<String, Object> writeBody(String ctx, String name) {
        Map<String, Object> b = new HashMap<>();
        b.put("context_id", ctx);
        b.put("name", name);
        b.put("doc", "policy hook probe");
        return b;
    }

    /** 两个 DENY context 真实建出（建帧 parent=/root 在允许面内）——读路径断言不能被「未知 context 400」污染。 */
    @BeforeEach
    void createProbeContexts() {
        for (String id : new String[]{DENY_WRITE, DENY_READ}) {
            Map<String, Object> body = new HashMap<>();
            body.put("context_id", id);
            body.put("parent_id", "/root");
            body.put("layer", "project");
            post("/contexts", body);
        }
    }

    @Test
    void writeDeniedContextIs403() {
        ResponseEntity<Map<String, Object>> resp =
                post("/memories/doc-save", writeBody(DENY_WRITE, "policy-probe-w1"));
        assertThat(resp.getStatusCode().value()).isEqualTo(403);
        assertThat(resp.getBody()).containsKey("error");
    }

    @Test
    void readAxisIsIndependentOfWriteDenial() {
        // 写被拒的 context，读入口照常放行（策略只拒它的写轴）
        ResponseEntity<Map<String, Object>> resp =
                get("/memories/search?q={q}&context_id={c}", "policy probe", DENY_WRITE);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void createUnderDeniedParentIs403() {
        Map<String, Object> body = new HashMap<>();
        body.put("context_id", "/s-policy-child");
        body.put("parent_id", DENY_WRITE);
        body.put("layer", "session");
        assertThat(post("/contexts", body).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void getPostLocateReadDeniedIs403() {
        // 写轴放行（DENY_READ 只拒读）→ 条目可写入；get 定位成功后读裁决拦截
        ResponseEntity<Map<String, Object>> written =
                post("/memories/doc-save", writeBody(DENY_READ, "policy-probe-r1"));
        assertThat(written.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map<String, Object>> resp =
                get("/memories/get?context_id={c}&name={n}", DENY_READ, "policy-probe-r1");
        assertThat(resp.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void promoteToDeniedTargetIs403() {
        Map<String, Object> body = new HashMap<>();
        body.put("mem_ids", List.of("00000000-0000-0000-0000-000000000000"));
        body.put("target", DENY_WRITE);
        assertThat(post("/lifecycle/promote", body).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void malformedContextStill400Not403() {
        // 空值护栏：context_id 缺失不进策略裁决，照旧走域校验 400
        Map<String, Object> body = new HashMap<>();
        body.put("name", "policy-probe-noctx");
        body.put("doc", "no context probe");
        assertThat(post("/memories/doc-save", body).getStatusCode().value()).isEqualTo(400);
    }
}
