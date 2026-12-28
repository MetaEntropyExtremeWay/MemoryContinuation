package com.meew.service;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * /memories/get 按名取的链闭包：context_id+name 沿链就近遮蔽（与 funcall 分发
 * lookupRow 同一作用域语义），mem_id 直取精确不走链。跨层 doc-get 是注入面尾注
 * 全文口 (doc-get '名) 的常态路径——session 读 project/root 层条目。
 */
public class ItemChainTest extends LifecycleHarness {

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String contextId, String name) {
        return (Map<String, Object>) rest.getForObject(
                "/memories/get?context_id={c}&name={n}&facet=doc", Map.class, contextId, name);
    }

    @Test
    void byNameWalksChainAndNearestShadowing() {
        ctx("/p-itc", "/root", "project");
        ctx("/s-itc", "/p-itc", "session");
        rec("/p-itc", "itc-row", "project layer doc", null, null);

        // session 按名取 → 命中 project 层条目（沿链），行归属仍标真实所在层
        Map<String, Object> hit = get("/s-itc", "itc-row");
        assertThat(hit.get("context_id")).isEqualTo("/p-itc");
        assertThat(hit.get("doc")).isEqualTo("project layer doc");

        // 就近遮蔽：session 层同名写入后，再取命中的是 session 版（链序即优先级）
        rec("/s-itc", "itc-row", "session layer doc", null, null);
        assertThat(get("/s-itc", "itc-row").get("doc")).isEqualTo("session layer doc");

        // 链上确实无此名 → 404（TestRestTemplate 4xx 不抛，回 error body）
        Map<String, Object> miss = get("/s-itc", "no-such-row");
        assertThat(miss.get("error")).isEqualTo("memory not found");
    }
}
