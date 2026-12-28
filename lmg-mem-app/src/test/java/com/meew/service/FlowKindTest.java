package com.meew.service;

import com.meew.support.AbstractPgTest;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * flow 资产面写路径与取回口：kind 入枚举、name/doc/value 必填、schedule 互斥
 * （借宿只认 funcall）、槽位与签名服务端计算（客户端提交剥离）、同名 upsert 漂移
 * 清 streak + 审计、typed kind 校验拒错 kind（facet=body 探测 404——不进技能分发）、
 * /get 路由 flow 分支、任务体三态（flowcall 首符号）。类内各用例独立 name（f- 前缀）。
 */
public class FlowKindTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    private static final ObjectMapper OM = new ObjectMapper();

    /** 夹具隔离 context（project 层，parent=/root）：不在任何测试 session 的链上——
     *  /root 是共享链尾，往里插行会被别家的 min_score=0 归因探针（链内全收）吸进候选。 */
    private static final String CTX = "/f-flow";

    @BeforeEach
    void ensureCtx() {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) "
                + "VALUES (?,?,?,?,0) ON CONFLICT (context_id) DO NOTHING", CTX, "/root", "project", CTX);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> meta(Map<String, Object> resp) {
        return (Map<String, Object>) resp.get("meta");
    }

    private ResponseEntity<Map<String, Object>> save(Map<String, Object> body) {
        return rest.exchange("/memories/skill-save", HttpMethod.POST, new HttpEntity<>(body),
                new ParameterizedTypeReference<Map<String, Object>>() {});
    }

    private Map<String, Object> get(String name) {
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=" + CTX + "&name=" + name, HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private void createFlow(String name, String doc, String value) {
        ResponseEntity<Map<String, Object>> r = save(Map.of(
                "context_id", CTX, "kind", "flow", "name", name, "doc", doc, "value", value));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void flowCreateComputesSlotsSignatureAndManagedDefaults() {
        String value = "(then (task \"t\" (code (list input.host input.path))) "
                + "(task \"u\" (intent \"use input.host\")))";
        createFlow("f-sig", "扫描并导出目标清单", value);

        Map<String, Object> resp = get("f-sig");
        assertThat(resp.get("kind")).isEqualTo("flow");
        assertThat(resp.get("value")).isEqualTo(value);
        assertThat(meta(resp).get("slots")).isEqualTo(List.of("host", "path"));
        assertThat((String) meta(resp).get("signature_hash")).matches("[0-9a-f]{16}");
        assertThat(meta(resp)).containsEntry("flow_status", "candidate")
                .containsEntry("success_streak", 0)
                .containsEntry("fallback_count", 0)
                .containsEntry("mis_hit_count", 0);
        assertThat(meta(resp)).containsKey("last_verified_at");
    }

    @Test
    void flowStripsClientManagedKeysAndKeepsPassthrough() {
        ResponseEntity<Map<String, Object>> r = save(Map.of(
                "context_id", CTX, "kind", "flow", "name", "f-strip",
                "doc", "d", "value", "(task \"t\" (code input.prefix))",
                "meta", Map.of(
                        "probe_first", true, "success_streak", 99, "signature_hash", "fake",
                        "slots", List.of("hacked"), "flow_status", "stable")));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> m = meta(get("f-strip"));
        assertThat(m.get("probe_first")).isEqualTo(true); // 透传键保留（沉淀面生成）
        assertThat(m).containsEntry("success_streak", 0)
                .containsEntry("flow_status", "candidate"); // 客户端提交剥离、服务端值生效
        assertThat((String) m.get("signature_hash")).matches("[0-9a-f]{16}");
        assertThat(m.get("slots")).isEqualTo(List.of("prefix"));
    }

    @Test
    void flowRequiresNameDocValue() {
        assertThat(save(Map.of("context_id", CTX, "kind", "flow", "doc", "d", "value", "v"))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(save(Map.of("context_id", CTX, "kind", "flow", "name", "f-nd", "value", "v"))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(save(Map.of("context_id", CTX, "kind", "flow", "name", "f-nd", "doc", "d"))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void flowRejectsScheduleKey() {
        ResponseEntity<Map<String, Object>> r = save(Map.of(
                "context_id", CTX, "kind", "flow", "name", "f-sch", "doc", "d", "value", "v",
                "meta", Map.of("schedule", Map.of("type", "every", "every", 60))));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(r.getBody())).contains("kind=funcall");
    }

    @Test
    void typedDefnProbeRejectsFlow() {
        // 内核派发面（facet=body&kind=defn）：flow 行不进技能分发，错 kind 404 + miss 审计
        createFlow("f-skg", "d", "(task \"t\" (code input.x))");
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=" + CTX + "&name=f-skg&facet=body&kind=defn", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((String) r.getBody().get("error")).contains("found kind=flow"); // message 带实际 kind
    }

    @Test
    void typedFlowProbeRejectsNonFlow() {
        // flowcall 派发面（facet=body&kind=flow）：defn 行错 kind 404 + miss 审计
        save(Map.of("context_id", CTX, "kind", "defn", "name", "f-flgate",
                "doc", "d", "value", "(define (f-flgate) 1)"));
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/memories/get?context_id=" + CTX + "&name=f-flgate&facet=body&kind=flow", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((String) r.getBody().get("error")).contains("found kind=defn");
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event='function_fetch' AND name='f-flgate' AND hit = false",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void getFlowValueAndAuditEvent() {
        createFlow("f-getv", "d", "(task \"t\" (code input.x))");
        Map<String, Object> resp = get("f-getv"); // 裸 get：auto-route flow → value 面 + flow_full_injected
        assertThat(resp.get("value")).isEqualTo("(task \"t\" (code input.x))");
        String memId = (String) resp.get("mem_id");
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'flow_full_injected' AND mem_id = ?",
                Integer.class, memId)).isEqualTo(1);

        // facet=body 与缺省同义（显式拼写同计量）；typed 命中（kind=flow）同面
        ResponseEntity<Map<String, Object>> typed = rest.exchange(
                "/memories/get?context_id=" + CTX + "&name=f-getv&facet=body&kind=flow", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(typed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(typed.getBody().get("value")).isEqualTo("(task \"t\" (code input.x))");
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'flow_full_injected' AND mem_id = ?",
                Integer.class, memId)).isEqualTo(2);
    }

    @Test
    void crossKindNameGuardCoversFlow() {
        createFlow("f-collide", "d", "(task \"t\" (code input.x))");
        ResponseEntity<Map<String, Object>> r = save(Map.of(
                "context_id", CTX, "kind", "defn", "name", "f-collide",
                "doc", "d", "value", "(define (f-collide) 1)"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(r.getBody())).contains("kind=flow");
    }

    @Test
    void flowUpsertDriftResetsStreakAndAudits() throws Exception {
        createFlow("f-drift", "v1 doc", "(task \"t\" (code input.host))");
        String sigBefore = (String) meta(get("f-drift")).get("signature_hash");
        String memId = (String) get("f-drift").get("mem_id");

        // 种子 success_streak=3（模拟埋点维护；客户端无提交面）
        String mj = db.queryForObject("SELECT meta::text FROM memories WHERE mem_id = ?",
                String.class, memId);
        Map<String, Object> seeded = OM.readValue(mj, new TypeReference<Map<String, Object>>() {});
        seeded.put("success_streak", 3);
        db.update("UPDATE memories SET meta = ?::jsonb WHERE mem_id = ?",
                OM.writeValueAsString(seeded), memId);

        // 同 value/doc upsert（只带透传键）：不漂移，计数保留
        save(Map.of("context_id", CTX, "kind", "flow", "name", "f-drift",
                "meta", Map.of("applicable", "scan tasks")));
        assertThat(meta(get("f-drift")).get("success_streak")).isEqualTo(3);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'flow_signature_drift' AND mem_id = ?",
                Integer.class, memId)).isEqualTo(0);

        // 换 value（槽位变）→ 漂移：streak 清零、签名换新、审计一行
        save(Map.of("context_id", CTX, "kind", "flow", "name", "f-drift",
                "value", "(task \"t\" (code input.other))"));
        Map<String, Object> after = meta(get("f-drift"));
        assertThat(after.get("success_streak")).isEqualTo(0);
        assertThat(after.get("slots")).isEqualTo(List.of("other"));
        assertThat((String) after.get("signature_hash")).isNotEqualTo(sigBefore);
        assertThat(after.get("applicable")).isEqualTo("scan tasks"); // 透传键跨 upsert 保留
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'flow_signature_drift' AND mem_id = ?",
                Integer.class, memId)).isEqualTo(1);
    }

    @Test
    void flowcallTaskHeadAcceptedAndUnknownRejected() {
        ResponseEntity<Map<String, Object>> ok = save(Map.of(
                "context_id", CTX, "kind", "funcall", "name", "f-fc",
                "doc", "scheduled flow call",
                "value", "(flowcall 'f-sig #:bind ((host \"h\")) #:fallback (intent \"fb\"))",
                "meta", Map.of("schedule", Map.of("type", "every", "every", 60))));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map<String, Object>> bad = save(Map.of(
                "context_id", CTX, "kind", "funcall", "name", "f-fc-bad",
                "doc", "bad head", "value", "(frob 'x)",
                "meta", Map.of("schedule", Map.of("type", "every", "every", 60))));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(bad.getBody())).contains("flowcall");
    }

    @Test
    void flowRuntimeStreakPromotesAndFallbackResets() {
        createFlow("f-life", "d", "(task \"t\" (code input.x))");

        for (int i = 0; i < 2; i++) {
            ResponseEntity<Map<String, Object>> r = rest.exchange("/flows/runtime", HttpMethod.POST,
                    new HttpEntity<>(Map.of("context_id", CTX, "name", "f-life", "result", "success")),
                    new ParameterizedTypeReference<Map<String, Object>>() {});
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        Map<String, Object> m2 = meta(get("f-life"));
        assertThat(m2).containsEntry("success_streak", 2).containsEntry("flow_status", "candidate");

        rest.exchange("/flows/runtime", HttpMethod.POST,
                new HttpEntity<>(Map.of("context_id", CTX, "name", "f-life", "result", "success")),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        Map<String, Object> m3 = meta(get("f-life"));
        assertThat(m3).containsEntry("success_streak", 3).containsEntry("flow_status", "stable");

        rest.exchange("/flows/runtime", HttpMethod.POST,
                new HttpEntity<>(Map.of("context_id", CTX, "name", "f-life", "result", "fallback")),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        Map<String, Object> mf = meta(get("f-life"));
        assertThat(mf).containsEntry("success_streak", 0)
                .containsEntry("fallback_count", 1)
                .containsEntry("flow_status", "stable");
    }

    @Test
    void flowRuntimeUnknownIs404() {
        ResponseEntity<Map<String, Object>> r = rest.exchange("/flows/runtime", HttpMethod.POST,
                new HttpEntity<>(Map.of("context_id", CTX, "name", "f-missing", "result", "success")),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @SuppressWarnings("unchecked")
    void flowcallTaskRegistersFlowDependencyAndBlocksDestroy() {
        createFlow("f-ref", "d", "(task \"t\" (code input.x))");
        ResponseEntity<Map<String, Object>> saved = save(Map.of(
                "context_id", CTX, "kind", "funcall", "name", "f-ref-task",
                "doc", "scheduled flow call",
                "value", "(flowcall 'f-ref #:bind () #:fallback (intent \"fb\"))",
                "meta", Map.of("schedule", Map.of("type", "every", "every", 60))));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        String taskId = (String) saved.getBody().get("mem_id");

        ResponseEntity<Map<String, Object>> blocked = rest.exchange("/memories/destroy", HttpMethod.POST,
                new HttpEntity<>(Map.of("context_id", CTX, "name", "f-ref")),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((List<String>) blocked.getBody().get("dependents")).contains(taskId);
    }

    @Test
    @SuppressWarnings("unchecked")
    void schedListExposesFlowDerivedFieldsWithoutValue() {
        save(Map.of(
                "context_id", CTX, "kind", "funcall", "name", "f-list-flow",
                "doc", "scheduled flow call",
                "value", "(flowcall 'f-sig #:bind ((host \"h\")) #:signature \"sig\" #:fallback (intent \"fb\"))",
                "meta", Map.of("schedule", Map.of("type", "every", "every", 60))));
        ResponseEntity<Map<String, Object>> r = rest.exchange(
                "/scheds?context_id=" + CTX + "&name=f-list-flow", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> row = ((List<Map<String, Object>>) r.getBody().get("items")).get(0);
        assertThat(row).containsEntry("body_kind", "flowcall")
                .containsEntry("flow_name", "f-sig")
                .containsEntry("flow_bind", "host")
                .containsEntry("flow_fallback", true)
                .doesNotContainKey("value");
    }
}
