package com.meew.service;

import com.meew.support.TestPg;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 读窗参数锁（scope=self + scope-lock=true 的独立 context，不继承 AbstractPgTest——
 * 基类共享 context 是缺省配置态）：请求级 scope 参数整面失效——传 descendants 也按
 * 配置 self 窗走（不存在「客户端选面压过服务端配置」）、传非法值不再 400（锁 =
 * 参数面消失，连校验都不做）、不传 scope 同样按配置窗。产品客户端从不传 scope，
 * 锁针对的是显式选面的调用方（bench 等）——服务端对读窗的唯一裁决权。
 * 数据面接线与基类同款（同一测试库；用例自建独立 context 节点、收尾排空队列）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"logging.file.name=", "lmg.mem.verbatim.scope=self",
                  "lmg.mem.verbatim.scope-lock=true",
                  // 检索断言走词面满分恒 1.0 过 min_score=0.5（同共享基座口径）；
                  // weighted 缺省的分派面在 VerbatimFusionTest 的独立 context
                  "lmg.mem.verbatim.fusion=max"})
public class VerbatimScopeLockTest {

    @Autowired
    protected TestRestTemplate rest;
    @Autowired
    JdbcTemplate db;
    @Autowired
    IndexingService indexing;

    @DynamicPropertySource
    static void testDatasource(DynamicPropertyRegistry registry) {
        TestPg.ensureRunning();
        registry.add("spring.datasource.url", TestPg::jdbcUrl);
        registry.add("spring.datasource.username", () -> TestPg.USER);
        registry.add("spring.datasource.password", () -> TestPg.USER);
        registry.add("lmg.mem.worker.enabled", () -> "false");
        registry.add("lmg.mem.lifecycle.enabled", () -> "false");
        registry.add("lmg.mem.verbatim.gc-enabled", () -> "false");
        registry.add("lmg.mem.token", () -> "");
    }

    /** 独立 context 节点（挂指定父下）。 */
    private String ctx(String parent, String layer) {
        String id = "/vb-sl-" + UUID.randomUUID();
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?, ?, ?, ?, ?)",
                id, parent, layer, id, System.currentTimeMillis());
        return id;
    }

    private void bulk(String ctxId, List<Map<String, Object>> rows) {
        rest.postForObject("/verbatim/bulk", Map.of("context_id", ctxId, "rows", rows), Map.class);
    }

    /** GET 查询（位置模板变量展开，CJK 参数安全编码）。 */
    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> get(String path, Map<String, Object> params) {
        StringBuilder url = new StringBuilder(path);
        List<Object> vals = new ArrayList<>();
        int i = 0;
        for (Map.Entry<String, Object> e : params.entrySet()) {
            url.append(i == 0 ? "?" : "&").append(e.getKey()).append("={v").append(i).append('}');
            vals.add(String.valueOf(e.getValue()));
            i++;
        }
        return rest.getForEntity(url.toString(), Map.class, vals.toArray());
    }

    private Map<String, Object> row(String role, String text) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("turn_role", role);
        m.put("text", text);
        return m;
    }

    @SuppressWarnings("unchecked")
    private List<String> hitTexts(ResponseEntity<Map> r) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> h : (List<Map<String, Object>>) r.getBody().get("results")) {
            out.add((String) h.get("text"));
        }
        return out;
    }

    @Test
    void lockedParamHasNoEffectConfiguredWindowWins() {
        String p = ctx("/root", "project");
        String s1 = ctx(p, "session");
        String s2 = ctx(p, "session");
        bulk(s1, List.of(row("user", "锁窗本会话行")));
        bulk(s2, List.of(row("user", "锁窗他窗行")));

        // 传 descendants（未锁时能跨会话）→ 仍只本会话行：参数不起作用，配置 self 生效
        assertThat(hitTexts(get("/verbatim/recent",
                Map.of("context_id", s1, "scope", "descendants"))))
                .containsExactly("锁窗本会话行");

        // 不传 scope → 同配置窗（产品客户端的常态路径）
        assertThat(hitTexts(get("/verbatim/recent", Map.of("context_id", s1))))
                .containsExactly("锁窗本会话行");

        // 非法值不再 400——锁下参数面整体消失（不生效、不校验）
        assertThat(get("/verbatim/recent",
                Map.of("context_id", s1, "scope", "up")).getStatusCode().value()).isEqualTo(200);

        // search 同源：锁下显式 descendants 检索仍配置 self 窗（只见本会话行）
        assertThat(hitTexts(get("/verbatim/search",
                new LinkedHashMap<>(Map.of("q", "锁窗", "context_id", s1,
                        "scope", "descendants", "min_score", "0.5")))))
                .containsExactly("锁窗本会话行");

        indexing.processBatch(100); // 收尾排空
    }
}
