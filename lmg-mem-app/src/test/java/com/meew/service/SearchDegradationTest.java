package com.meew.service;

import com.meew.service.embed.EmbeddingClient;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 向量路降级（缺路不炸全局、且可见）：查询向量化失败时 search 仍走全文 /
 * name 路返回、不再 500，且响应 degraded 字段带 vector-embed 标记（静默 0 分
 * 是另一种错答面）。起因：e2e 联调实测 embedding 端点间歇超时 → search 整体
 * 500（三路独立是设计既定口径，见 SearchService 类注释）。
 *
 * 测试上下文用「必然失败」的 EmbeddingClient 覆盖 stub：@Bean + @Primary
 * （@ConditionalOnMissingBean 在普通 @Configuration 上不保证求值顺序，
 * 直接条件顶替会双注册 NoUniqueBean——同 ReviewTest 的机制注记）。
 */
public class SearchDegradationTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    @TestConfiguration
    static class FailingEmbedConfig {
        @Bean
        @Primary
        EmbeddingClient failingEmbeddingClient() {
            return new EmbeddingClient() {
                @Override
                public String model() {
                    return "failing";
                }

                @Override
                public float[] embed(String text) {
                    throw new IllegalStateException("embedding outage (test)");
                }

                @Override
                public List<float[]> embedBatch(List<String> texts) {
                    throw new IllegalStateException("embedding outage (test)");
                }
            };
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void embeddingOutageStillServesFulltextAndName() {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                "/s4-deg", "/root", "session", "/s4-deg");
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/skill-save", Map.of(
                "context_id", "/s4-deg", "kind", "defn", "name", "s4-deg-skill",
                "doc", "degradation probe distinctive doc text",
                "value", "(define (s4-deg-skill x)\n  x)"), Map.class);
        assertThat(resp.get("mem_id")).isNotNull();

        // 词面命中：全文路（trgm/包含率）承担召回；不 500
        Map<String, Object> byText = rest.getForObject(
                "/memories/search?q={q}&context_id={c}", Map.class,
                "degradation probe distinctive doc text", "/s4-deg");
        List<Map<String, Object>> textHits = (List<Map<String, Object>>) byText.get("results");
        assertThat(textHits).isNotEmpty();
        assertThat(textHits.get(0).get("name")).isEqualTo("s4-deg-skill");
        // 降级必须可见（曾静默 0 分：调用方无从知道向量路没走）
        assertThat((List<String>) byText.get("degraded")).containsExactly("vector-embed");

        // name 精确路同样独立可用，degraded 口径一致
        Map<String, Object> byName = rest.getForObject(
                "/memories/search?q={q}&context_id={c}", Map.class, "s4-deg-skill", "/s4-deg");
        List<Map<String, Object>> nameHits = (List<Map<String, Object>>) byName.get("results");
        assertThat(nameHits).isNotEmpty();
        assertThat(nameHits.get(0).get("name")).isEqualTo("s4-deg-skill");
        assertThat((List<String>) byName.get("degraded")).containsExactly("vector-embed");
    }
}
