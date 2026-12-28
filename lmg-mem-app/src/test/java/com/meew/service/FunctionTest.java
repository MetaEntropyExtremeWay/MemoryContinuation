package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * function 集成测试：value 唯一出口的取回契约（typed 派发面 facet=body&kind=defn
 * 与 auto 路由）、kind 校验 miss 留痕、audit_log 的 hit / miss 留痕。频控本身在
 * 独立上下文另测（FunctionRateLimitTest）；本上下文用缺省限 600 次，互不干扰。
 */
public class FunctionTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    private void ctx(String id) {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                id, "/root", "session", id);
    }

    @SuppressWarnings("unchecked")
    private String recFn(String ctxId, String kind, String name, String doc, String value) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("context_id", ctxId);
        body.put("kind", kind);
        body.put("name", name);
        body.put("doc", doc);
        if (value != null) {
            body.put("value", value);
        }
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject(
                "defn".equals(kind) || "funcall".equals(kind) ? "/memories/skill-save" : "/memories/doc-save", body, Map.class);
        return (String) resp.get("mem_id");
    }

    /** typed 派发面（funcall 执行链取技能体）：facet=body&kind=defn。 */
    private Map<String, Object> fn(String ctxId, String name) {
        return rest.exchange("/memories/get?context_id={c}&name={n}&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, ctxId, name).getBody();
    }

    /** auto 路由直取（无 facet）：管理 / 取用面——funcall-kind 行的 value 出口。 */
    private Map<String, Object> auto(String ctxId, String name) {
        return rest.exchange("/memories/get?context_id={c}&name={n}", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, ctxId, name).getBody();
    }

    private int auditCount(String name, boolean hit) {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name = ? AND hit = ?",
                Integer.class, name, hit);
        return n == null ? 0 : n;
    }

    // ---------------------------------------------------------------- 取回契约

    @Test
    void defnByNameReturnsValueVersionMeta() {
        String c = "/s5-fn-a";
        ctx(c);
        recFn(c, "defn", "s5-fn-weather", "weather lookup skill", "(define (s5-fn-weather city)\n  city)");

        Map<String, Object> resp = fn(c, "s5-fn-weather");
        assertThat(resp.get("value")).isEqualTo("(define (s5-fn-weather city)\n  city)");
        assertThat(resp.get("kind")).isEqualTo("defn");
        assertThat(resp.get("name")).isEqualTo("s5-fn-weather");
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) resp.get("meta");
        assertThat(((Number) meta.get("version")).intValue()).isEqualTo(1); // version 注入
    }

    @Test
    void funcallAllowedAndEmptyValueReturnsVerbatim() { // funcall 未带 value：空串原样返回，不猜语义——value 取用走 auto 路由（typed 派发面 kind=defn 不放 funcall-kind 行）
        String c = "/s5-fn-b";
        ctx(c);
        recFn(c, "funcall", "s5-fn-call", "wrapped call", "(s5-fn-call \"x\")");
        recFn(c, "funcall", "s5-fn-empty", "empty body call", null);

        assertThat(auto(c, "s5-fn-call").get("value")).isEqualTo("(s5-fn-call \"x\")");
        assertThat(auto(c, "s5-fn-empty").get("value")).isEqualTo("");
    }

    @Test
    void memIdFetchWorks() {
        String c = "/s5-fn-c";
        ctx(c);
        String id = recFn(c, "defn", "s5-fn-byid", "by id skill", "(define (s5-fn-byid x)\n  x)");

        Map<String, Object> resp = rest.exchange("/memories/get?mem_id={m}&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, id).getBody();
        assertThat(resp.get("value")).isEqualTo("(define (s5-fn-byid x)\n  x)");
    }

    // ---------------------------------------------------------------- 校验与错误

    @Test
    void isKindRejectedAndAuditedAsMiss() {
        String c = "/s5-fn-d";
        ctx(c);
        recFn(c, "is", "s5-fn-fact", "a plain statement", null);

        ResponseEntity<Map<String, Object>> re = rest.exchange(
                "/memories/get?context_id={c}&name={n}&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, c, "s5-fn-fact");
        assertThat(re.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND); // kind 校验不符 = 未找到（is 无 body 语义）
        assertThat(auditCount("s5-fn-fact", false)).isEqualTo(1); // 校验拒也是一次留痕（404 前置）
    }

    @Test
    void unknownName404AndAuditedAsMiss() {
        String c = "/s5-fn-e";
        ctx(c);
        ResponseEntity<Map<String, Object>> re = rest.exchange(
                "/memories/get?context_id={c}&name={n}&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, c, "s5-fn-nope");
        assertThat(re.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(re.getBody()).containsKey("error");
        assertThat(auditCount("s5-fn-nope", false)).isEqualTo(1); // typed 探测未找到留痕
    }

    @Test
    void destroyed404() {
        String c = "/s5-fn-f";
        ctx(c);
        String id = recFn(c, "defn", "s5-fn-dead", "dead skill", "(define (s5-fn-dead x)\n  x)");
        rest.postForEntity("/memories/destroy", Map.of("mem_id", id), Map.class);

        assertThat(rest.getForEntity("/memories/get?mem_id={m}&facet=body&kind=defn", Map.class, id)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND); // 分发口不给死代码（PK 取值 active 限定）
    }

    @Test
    void missingParams400() {
        assertThat(rest.getForEntity("/memories/get?facet=body&kind=defn", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // mem_id 与 context_id+name 至少其一
    }

    // ---------------------------------------------------------------- 审计

    @Test
    void auditRowPerHit() {
        String c = "/s5-fn-g";
        ctx(c);
        recFn(c, "defn", "s5-fn-aud", "audit probe skill", "(define (s5-fn-aud x)\n  x)");
        fn(c, "s5-fn-aud");
        assertThat(auditCount("s5-fn-aud", true)).isEqualTo(1);
        fn(c, "s5-fn-aud");
        assertThat(auditCount("s5-fn-aud", true)).isEqualTo(2); // 每次取回一行
    }

    // ---------------------------------------------------------------- 链闭包（按名取与 search 同作用域）

    /** 三层链 root → project → session；技能落在 root，从 session 按名取（跨层 funcall 常态路径）。
     *  created_at 用真实时间戳（非 0）：unevaluated-sessions 取 created_at 升序 top-N，
     *  时间戳 0 的新 session 会把别类测试待断言的行挤出窗口（跨类共享库的隐性耦合）。 */
    @Test
    @SuppressWarnings("unchecked") // Jackson 反序列化 Map 的既定形状，类型系统表达不了
    void byNameResolvesAlongChainToRoot() {
        long now = System.currentTimeMillis();
        String proj = "/s5-fn-proj";
        String sess = "/s5-fn-sess";
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,?)",
                ps -> { ps.setString(1, proj); ps.setString(2, "/root"); ps.setString(3, "project"); ps.setString(4, proj); ps.setLong(5, now); });
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,?)",
                ps -> { ps.setString(1, sess); ps.setString(2, proj); ps.setString(3, "session"); ps.setString(4, sess); ps.setLong(5, now); });
        recFn("/root", "defn", "s5-fn-root-skill", "root level skill", "(define (s5-fn-root-skill x)\n  x)");

        Map<String, Object> resp = fn(sess, "s5-fn-root-skill"); // session 起，链上溯到 root 命中
        assertThat(resp.get("value")).isEqualTo("(define (s5-fn-root-skill x)\n  x)");
        assertThat(((Number) ((Map<String, Object>) resp.get("meta")).get("version")).intValue()).isEqualTo(1);
    }

    /** 就近遮蔽：session 与 root 同名，session 的定义胜出（链序即优先级）。 */
    @Test
    void byNameNearestLayerShadowsRoot() {
        String sess = "/s5-fn-shadow";
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,?)",
                ps -> { ps.setString(1, sess); ps.setString(2, "/root"); ps.setString(3, "session"); ps.setString(4, sess); ps.setLong(5, System.currentTimeMillis()); });
        recFn("/root", "defn", "s5-fn-dup", "root version", "(define (s5-fn-dup x)\n  'root)");
        recFn(sess, "defn", "s5-fn-dup", "session version", "(define (s5-fn-dup x)\n  'session)");

        assertThat((String) fn(sess, "s5-fn-dup").get("value")).contains("'session");
    }

    /** 整链 miss → 404 + 审计一行（不是逐层各记一行）。 */
    @Test
    void wholeChainMiss404SingleAuditRow() {
        String sess = "/s5-fn-miss";
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,?)",
                ps -> { ps.setString(1, sess); ps.setString(2, "/root"); ps.setString(3, "session"); ps.setString(4, sess); ps.setLong(5, System.currentTimeMillis()); });
        ResponseEntity<Map<String, Object>> re = rest.exchange(
                "/memories/get?context_id={c}&name={n}&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {}, sess, "s5-fn-ghost");
        assertThat(re.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(auditCount("s5-fn-ghost", false)).isEqualTo(1);
    }
}
