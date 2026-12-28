package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 统一取回口 /memories/get（唯一取回端点），三轴正交——定位 × 校验（kind）×
 *  取面（facet）：facet 缺省按实际 kind 自动路由（is → doc 面 / defn·funcall·flow
 *  → value 面），facet=body 与缺省同义、facet=doc 纯读（旧 defn/flow 派发闸已删，
 *  未知 facet 400——严格性归 kind 参数：不符 404 + miss 审计）。 */
public class GetEndpointTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    private String saveIs(String name) {
        Map<String, Object> body = Map.of(
                "context_id", "/root", "name", name, "doc", "fact doc of " + name);
        @SuppressWarnings("unchecked")
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/doc-save", body, Map.class);
        return (String) resp.get("mem_id");
    }

    private void saveSkill(String name, String kind, String value) {
        Map<String, Object> body = new HashMap<>();
        body.put("context_id", "/root");
        body.put("name", name);
        body.put("doc", "skill doc of " + name);
        body.put("value", value);
        body.put("kind", kind);
        rest.postForObject("/memories/skill-save", body, Map.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void isRoutesToDocFace() {
        String id = saveIs("g-alpha-fact");
        ResponseEntity<Map<String, Object>> r = rest.exchange("/memories/get?mem_id=" + id,
                HttpMethod.GET, null, new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = r.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("kind")).isEqualTo("is");
        assertThat(body.get("doc")).isEqualTo("fact doc of g-alpha-fact");
        assertThat(body).doesNotContainKey("value"); // is 路由 doc 面：value 键不出现（facet=doc 同形）
        assertThat(body.get("status")).isEqualTo("active");
        Map<String, Object> meta = (Map<String, Object>) body.get("meta");
        assertThat(meta.get("version")).isEqualTo(1);
        assertThat(meta.get("layer")).isEqualTo("root"); // 行属层透出（by-id 路径）：/memory 下钻只读标记的数据面
    }

    @Test
    @SuppressWarnings("unchecked")
    void defnRoutesToValueFace() {
        saveSkill("g-beta-skill", "defn", "(define (g-beta-skill) 42)");
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=/root&name=g-beta-skill", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = r.getBody();
        assertThat(body.get("kind")).isEqualTo("defn");
        assertThat(body.get("value")).isEqualTo("(define (g-beta-skill) 42)"); // defn 路由 value 面（facet=body 同语义）
        assertThat(body.get("doc")).isEqualTo("skill doc of g-beta-skill");    // 统一口补齐 doc 面
        Map<String, Object> meta = (Map<String, Object>) body.get("meta");
        assertThat(meta.get("version")).isEqualTo(1);
        assertThat(meta.get("layer")).isEqualTo("root"); // 行属层透出（by-name 路径）：与 search/load 的 toHit 同口径
    }

    @Test
    void funcallRoutesToValueFace() {
        saveSkill("g-gamma-fn", "funcall", "(native http-get url)");
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=/root&name=g-gamma-fn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("kind")).isEqualTo("funcall");
        assertThat(r.getBody().get("value")).isEqualTo("(native http-get url)");
    }

    @Test
    void kindFilterAndMiss() {
        String id = saveIs("g-delta-fact");
        ResponseEntity<Map<String, Object>> mismatch = rest.exchange(
                "/memories/get?mem_id=" + id + "&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND); // 校验器不符 = 未找到
        assertThat((String) mismatch.getBody().get("error")).contains("is"); // message 带实际 kind，修法自明
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND mem_id = ? AND hit = false",
                Integer.class, id)).isEqualTo(1); // 校验拒也是解析 miss：404 前留痕

        ResponseEntity<Map<String, Object>> match = rest.exchange(
                "/memories/get?mem_id=" + id + "&kind=is", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(match.getStatusCode()).isEqualTo(HttpStatus.OK);

        // typed 探测未找到同样留痕（「每次解析含 miss」契约随 kind 轴走）；裸读未找到不审计
        assertThat(rest.getForEntity("/memories/get?context_id=/root&name=g-no-such-fact&kind=defn",
                Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name = 'g-no-such-fact'",
                Integer.class)).isEqualTo(1);
        assertThat(rest.getForEntity("/memories/get?mem_id=nope", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name IS NULL AND mem_id IS NULL",
                Integer.class)).isZero(); // kind 缺席的裸读未找到：纯读口径不审计
        assertThat(rest.getForEntity("/memories/get", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // 无定位参数：facet 显隐同口径
    }

    // ---------------------------------------------------------------- facet 显式钉面

    @Test
    void facetDocIsPureReadOnAnyKind() {
        // funcall 行走 doc 面：value 不出、不进 fetch 计费（无 function_fetch 审计行）——
        // 运行态探针 / 下钻纯读口径（原独立 doc 端点的硬保证）
        saveSkill("g-eta-fn", "funcall", "(native http-get url)");
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=/root&name=g-eta-fn&facet=doc", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> body = r.getBody();
        assertThat(body).doesNotContainKey("value");
        assertThat(body.get("doc")).isEqualTo("skill doc of g-eta-fn");
        Integer fetches = db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name='g-eta-fn'",
                Integer.class);
        assertThat(fetches).isZero(); // 纯读不耗 fetch 面（不限流不审计不强化）
    }

    @Test
    void typedDefnProbeRejectsFuncallKind() {
        // 内核派发面（facet=body&kind=defn）：funcall-kind 行是任务体/调用封装（value 非
        // (defn ...) 形态），错 kind 404 + miss 审计——比送内核解析报错干净（原 facet=defn
        // 派发闸的职责归 kind 参数后的等价语义）
        saveSkill("g-theta-fn", "funcall", "(native http-get url)");
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=/root&name=g-theta-fn&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((String) r.getBody().get("error")).contains("found kind=funcall"); // message 带实际 kind
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name='g-theta-fn' AND hit = false",
                Integer.class)).isEqualTo(1); // 校验拒留痕（404 前置）
    }

    @Test
    void facetBodyIsExplicitAutoRoute() {
        // fixture 隔离 context（不在任何测试 session 的链上）：/root 是共享链尾，往里加行
        // 会把别家的 min_score=0 归因探针候选窗口顶穿（SearchTest 实证）
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) "
                + "VALUES (?,?,?,?,0) ON CONFLICT (context_id) DO NOTHING", "/g-body", "/root", "project", "/g-body");

        // facet=body 与缺省同义：is 落 doc 面（value 不出、纯读不计量）；defn 出 value（计量）
        Map<String, Object> factBody = Map.of(
                "context_id", "/g-body", "name", "g-iota-fact", "doc", "fact doc of g-iota-fact");
        rest.postForObject("/memories/doc-save", factBody, Map.class);
        ResponseEntity<Map<String, Object>> fact = rest.exchange(
                "/memories/get?context_id=/g-body&name=g-iota-fact&facet=body", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(fact.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(fact.getBody()).doesNotContainKey("value"); // is 的 body 面就是 doc（内容载体在 doc）
        assertThat(fact.getBody().get("doc")).isEqualTo("fact doc of g-iota-fact");

        Map<String, Object> skillBody = new HashMap<>();
        skillBody.put("context_id", "/g-body");
        skillBody.put("kind", "defn");
        skillBody.put("name", "g-kappa-skill");
        skillBody.put("doc", "skill doc of g-kappa-skill");
        skillBody.put("value", "(define (g-kappa-skill) 42)");
        rest.postForObject("/memories/skill-save", skillBody, Map.class);
        ResponseEntity<Map<String, Object>> skill = rest.exchange(
                "/memories/get?context_id=/g-body&name=g-kappa-skill&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(skill.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(skill.getBody().get("value")).isEqualTo("(define (g-kappa-skill) 42)"); // typed 命中：value 面
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name='g-kappa-skill' AND hit = true",
                Integer.class)).isEqualTo(1); // 命中取值计量
    }

    @Test
    void invalidFacetRejected() {
        // 旧派发闸 facet=defn/flow 硬切（0.9.71 起 unknown facet）；严格性归 kind 参数
        assertThat(rest.getForEntity("/memories/get?context_id=/root&name=g-alpha-fact&facet=defn",
                Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/get?context_id=/root&name=g-alpha-fact&facet=flow",
                Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    /** 已删除的旧取回端点（收编进 /get facet）：404 而非 500——无映射路径的诚实信号。 */
    @Test
    void retiredEndpointsReturn404Not500() {
        assertThat(rest.getForEntity("/memories/doc-get?context_id=/root&name=g-alpha-fact",
                Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.getForEntity("/memories/skill-get?context_id=/root&name=g-beta-skill",
                Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
