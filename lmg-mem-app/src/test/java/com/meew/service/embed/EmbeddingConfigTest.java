package com.meew.service.embed;

import com.meew.service.embed.impl.StubEmbeddingClient;

import com.meew.config.EmbeddingConfig;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * embedding 装配的严格模式（无 PG、纯上下文级，毫秒级）：
 * required=true + stub 拒启（语义盲防线——评测 / 生产 ingest 宁可起不来，
 * 也不静默用 hash 向量产出全盲语义路）；缺省 required=false 时 stub 正常
 * 装配，且 health 明示「非语义」（开发形态不装作有语义召回）。
 * openai 探活分支需真实端点，不在单测打网络（由装配日志 / health 兜底）。
 */
class EmbeddingConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(EmbeddingConfig.class);

    @Test
    void requiredStubRefusesToStart() {
        runner.withPropertyValues(
                        "lmg.mem.embed.provider=stub",
                        "lmg.mem.embed.required=true")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseMessage("lmg.mem.embed.required=true but provider=stub"
                                    + " — refusing to start with non-semantic hash vectors");
                });
    }

    @Test
    void defaultStubWiresAndHealthMarksNonSemantic() {
        // required 显式钉 false：system property 压过 shell 环境的 LMG_MEM_EMBED_REQUIRED
        // （source 过 env.ps1 的 shell 会带真值进来拒启 stub）。本例验「required 非 true
        // 时 stub 正常装配 + health 明示非语义」，不验缺省值本身（那是 yml 的事）。
        runner.withPropertyValues(
                        "lmg.mem.embed.provider=stub",
                        "lmg.mem.embed.required=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(EmbeddingClient.class))
                            .isInstanceOf(StubEmbeddingClient.class);
                    Health h = ctx.getBean(EmbedHealth.class).toHealth();
                    assertThat(h.getStatus().getCode()).isEqualTo("UP");
                    assertThat(h.getDetails()).containsEntry("provider", "stub");
                    assertThat(h.getDetails()).containsKey("note"); // 非语义明示
                });
    }
}
