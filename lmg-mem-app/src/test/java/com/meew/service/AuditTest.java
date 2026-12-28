package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审计全量集成测试：write / search / load_context / destroy 四事件
 * 经 HTTP 各落一行——挂载点在 api 组合层（业务事务之外即时提交），检索事件记
 * 范围（context_id）与数量（hits）、不记 q 原文。function_fetch 留痕在
 * function 取回的审计行（收编统一 AuditService 后行为不变）；拒绝路径
 * （403/409）的审计回归锁在 lifecycle/ReviewTest（403 场景那里才可注入策略）。
 * 调用方来源（src 查询参数 -> source 列，含直连 NULL / 超长截断）同在本类。
 */
public class AuditTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    private List<Map<String, Object>> rows(String event, String memId) {
        return memId == null
                ? db.queryForList("SELECT * FROM audit_log WHERE event = ? ORDER BY id DESC LIMIT 5", event)
                : db.queryForList("SELECT * FROM audit_log WHERE event = ? AND mem_id = ? ORDER BY id DESC LIMIT 5",
                        event, memId);
    }

    @Test
    @SuppressWarnings("unchecked")
    void writeSearchLoadContextDestroyAllAudited() {
        // write：成功写入一行（范围 + 命名 + kind）
        Map<String, Object> w = (Map<String, Object>) rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "a-w", "doc", "audit row write probe"),
                Map.class);
        String id = (String) w.get("mem_id");
        Map<String, Object> write = rows("write", id).get(0);
        assertThat(write.get("context_id")).isEqualTo("/root");
        assertThat(write.get("name")).isEqualTo("a-w");
        assertThat(write.get("kind")).isEqualTo("is");
        assertThat(write.get("hit")).isEqualTo(true);

        // search：范围 + 数量（hits 与响应结果数一致），无 mem_id 归属
        Map<String, Object> s = rest.getForObject(
                "/memories/search?q={q}&context_id={c}", Map.class, "audit row write probe", "/root");
        int resultCount = ((List<Object>) s.get("results")).size();
        Map<String, Object> searchRow = rows("search", null).get(0);
        assertThat(searchRow.get("context_id")).isEqualTo("/root");
        assertThat(((Number) searchRow.get("hits")).intValue()).isEqualTo(resultCount);
        assertThat(searchRow.get("hit")).isEqualTo(resultCount > 0);
        assertThat(searchRow.get("mem_id")).isNull(); // 多命中事件不归属单条

        // load_context：同口径（审计数量 = 双区注入总量 results + ambient）
        Map<String, Object> lc = rest.getForObject("/memories/load-context?context_id={c}", Map.class, "/root");
        int lcCount = ((List<Object>) lc.get("results")).size() + ((List<Object>) lc.get("ambient")).size();
        Map<String, Object> loadRow = rows("load_context", null).get(0);
        assertThat(loadRow.get("context_id")).isEqualTo("/root");
        assertThat(((Number) loadRow.get("hits")).intValue()).isEqualTo(lcCount);

        // destroy：成功一行 hit=true
        rest.postForObject("/memories/destroy", Map.of("mem_id", id), Map.class);
        Map<String, Object> destroyRow = rows("destroy", id).get(0);
        assertThat(destroyRow.get("hit")).isEqualTo(true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void srcParamLandsOnAuditRowAsSource() {
        // 带 src：网关追加的调用方标签落到审计行 source 列
        Map<String, Object> w = (Map<String, Object>) rest.postForObject("/memories/doc-save?src=mcp:claude-code", Map.of(
                "context_id", "/root", "kind", "is", "name", "a-src", "doc", "source label probe"),
                Map.class);
        assertThat(rows("write", (String) w.get("mem_id")).get(0).get("source"))
                .isEqualTo("mcp:claude-code");

        // 不带 src：直连流量无来源，source 为 NULL
        Map<String, Object> w2 = (Map<String, Object>) rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "a-nosrc", "doc", "source null probe"),
                Map.class);
        assertThat(rows("write", (String) w2.get("mem_id")).get(0).get("source")).isNull();

        // 超长 src：截断到列宽 64，防 VARCHAR(64) 拒收整条写入
        Map<String, Object> w3 = (Map<String, Object>) rest.postForObject("/memories/doc-save?src=" + "x".repeat(70), Map.of(
                "context_id", "/root", "kind", "is", "name", "a-long", "doc", "source truncate probe"),
                Map.class);
        assertThat(rows("write", (String) w3.get("mem_id")).get(0).get("source"))
                .isEqualTo("x".repeat(64));
    }
}
