package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * /memories/get body 面（typed 派发面 facet=body&kind=defn）频控（独立上下文：窗口
 * 600ms、限 2 次，不污染共享上下文的缺省 600 次）。固定窗口全局计数：窗口内第 3 次
 * 429，窗口翻滚后恢复——窗口长度可配正是为免测试空等缺省 60s。
 */
@TestPropertySource(properties = {
        "lmg.mem.function.rate-limit=2",
        "lmg.mem.function.rate-window-ms=600"
})
public class FunctionRateLimitTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    @Test
    void rejectsOverLimitThenRecoversAfterWindowRolls() throws InterruptedException {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                "/s5-rl", "/root", "session", "/s5-rl");
        rest.postForObject("/memories/skill-save", Map.of(
                "context_id", "/s5-rl", "kind", "defn", "name", "s5-rl-fn",
                "doc", "rate limit probe", "value", "(define (s5-rl-fn x)\n  x)"), Map.class);

        String uri = "/memories/get?context_id={c}&name={n}&facet=body&kind=defn";
        assertThat(rest.getForEntity(uri, Map.class, "/s5-rl", "s5-rl-fn").getStatusCode())
                .isEqualTo(HttpStatus.OK); // 窗口内第 1 次
        assertThat(rest.getForEntity(uri, Map.class, "/s5-rl", "s5-rl-fn").getStatusCode())
                .isEqualTo(HttpStatus.OK); // 第 2 次
        ResponseEntity<Map<String, Object>> third = rest.exchange(uri, HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, "/s5-rl", "s5-rl-fn");
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS); // 第 3 次超限
        assertThat(third.getBody()).containsKey("error");
        // 被限流调用不入 audit 表（hit 语义是「取到 body」）
        Integer audited = db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name='s5-rl-fn'",
                Integer.class);
        assertThat(audited).isEqualTo(2); // 仅两次真实解析

        Thread.sleep(700); // 窗口翻滚
        assertThat(rest.getForEntity(uri, Map.class, "/s5-rl", "s5-rl-fn").getStatusCode())
                .isEqualTo(HttpStatus.OK); // 新窗口恢复
    }

    @Test
    void missesDoNotConsumeQuota() throws InterruptedException {
        // 探查性 miss（404）不耗额度：连续 miss 不触发 429，且仍留审计痕；
        // 命中计数照旧（两次 OK 后第三次 429）。
        Thread.sleep(700); // 与上一用例的全局窗口隔离（JUnit 方法序不定，先滚窗再计）
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                "/s5-rl2", "/root", "session", "/s5-rl2");
        rest.postForObject("/memories/skill-save", Map.of(
                "context_id", "/s5-rl2", "kind", "defn", "name", "s5-rl2-fn",
                "doc", "miss quota probe", "value", "(define (s5-rl2-fn x)\n  x)"), Map.class);

        // 窗口内连打 5 次 miss（typed 探测未找到）：全是 404，绝不 429
        for (int i = 0; i < 5; i++) {
            assertThat(rest.getForEntity("/memories/get?context_id={c}&name={n}&facet=body&kind=defn", Map.class,
                    "/s5-rl2", "s5-rl2-no-such").getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }
        // miss 审计口径不变（仍留痕，只是不计数）
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name='s5-rl2-no-such' AND hit=false",
                Integer.class))
                .isEqualTo(5);

        // 命中照常限 2：两次 OK 后第三次 429
        String hitUri = "/memories/get?context_id={c}&name={n}&facet=body&kind=defn";
        assertThat(rest.getForEntity(hitUri, Map.class, "/s5-rl2", "s5-rl2-fn").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(hitUri, Map.class, "/s5-rl2", "s5-rl2-fn").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(hitUri, Map.class, "/s5-rl2", "s5-rl2-fn").getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // 共享库卫生：有活跃 defn 的 session 会占 unevaluated-sessions 缺省 limit=20，
        // 多余 session 会把后续类（PromotionTest）的断言窗口顶穿——打已评估标退出
        rest.postForObject("/lifecycle/session-evaluated", Map.of("context_id", "/s5-rl2"), Map.class);
    }
}
