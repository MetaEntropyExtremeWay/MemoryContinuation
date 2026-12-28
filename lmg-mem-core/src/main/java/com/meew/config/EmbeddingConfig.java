package com.meew.config;

import com.meew.service.embed.EmbedHealth;
import com.meew.service.embed.EmbeddingClient;
import com.meew.service.embed.impl.OpenAiEmbeddingClient;
import com.meew.service.embed.impl.RetryingEmbeddingClient;
import com.meew.service.embed.impl.StubEmbeddingClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;

/**
 * EmbeddingClient 装配：lmg.mem.embed.provider 选择实现（stub 缺省 / openai）。
 * 换模型 = 换配置 + 全量重建（emb_model 对账，设计既定机制）。
 *
 * required（缺省 false）是「语义盲」防线：true 时 stub 拒启、openai 启动探活失败拒启——
 * 评测 / 生产 ingest 前置，宁可起不来也不静默用 hash 向量产出全盲语义路。
 * 探活结果与 provider 经 {@link EmbedHealth} 进 actuator health（装配态可见）。
 */
@Configuration
public class EmbeddingConfig {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingConfig.class);

    @Bean
    public EmbedHealth embedHealth(@Value("${lmg.mem.embed.provider:stub}") String provider) {
        return new EmbedHealth(provider);
    }

    @Bean
    public EmbeddingClient embeddingClient(
            @Value("${lmg.mem.embed.provider:stub}") String provider,
            @Value("${lmg.mem.embed.base-url:}") String baseUrl,
            @Value("${lmg.mem.embed.api-key:}") String apiKey,
            @Value("${lmg.mem.embed.model:}") String model,
            @Value("${lmg.mem.embed.dimensions:0}") int dimensions,
            @Value("${lmg.mem.embed.timeout-ms:5000}") int timeoutMs,
            @Value("${lmg.mem.embed.retries:1}") int retries,
            @Value("${lmg.mem.embed.required:false}") boolean required,
            EmbedHealth health) {
        if ("stub".equalsIgnoreCase(provider)) {
            if (required) {
                throw new IllegalStateException(
                        "lmg.mem.embed.required=true but provider=stub — refusing to start with non-semantic hash vectors");
            }
            return new StubEmbeddingClient();
        }
        if ("openai".equalsIgnoreCase(provider)) {
            OpenAiEmbeddingClient client = new OpenAiEmbeddingClient(baseUrl, apiKey, model, timeoutMs, dimensions);
            try {
                // 单条探活：一次往返，把「端点死 / 配置错」从 ingest 期的静默失败提前到启动期。
                // 探活走裸 client 不带重试——required=true 要的是快而确定地拒启，不为一丝侥幸多等一轮超时
                long t0 = System.nanoTime();
                List<float[]> probe = client.embedBatch(List.of("ping"));
                long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();
                // 维度错配也是「配置错」：显式配了 dimensions 却返回异维，探活期即拒（否则
                // 异维向量只在入库时报错，评测灌库中途才发现）
                if (dimensions > 0 && (probe.isEmpty() || probe.get(0).length != dimensions)) {
                    throw new IllegalStateException("embed probe dimension mismatch: configured "
                            + dimensions + ", endpoint returned "
                            + (probe.isEmpty() ? 0 : probe.get(0).length)
                            + " — check LMG_MEM_EMBED_DIMENSIONS against the model's output dim");
                }
                health.markProbe(true, null, ms);
                log.info("embed startup probe ok ({} ms), connection pool warmed", ms);
            } catch (Exception e) {
                health.markProbe(false, e.getMessage(), -1);
                if (required) {
                    throw new IllegalStateException(
                            "embed startup probe failed (lmg.mem.embed.required=true): " + e.getMessage(), e);
                }
                log.warn("embed startup probe failed, continuing with degraded vector route: {}", e.getMessage());
            }
            // 运行期快速重试仅包瞬时类错（超时 / 5xx / 429），永久性错照抛；查询 / 写入两路同受益
            return retries > 0 ? new RetryingEmbeddingClient(client, retries) : client;
        }
        throw new IllegalStateException("unknown lmg.mem.embed.provider: " + provider + " (stub | openai)");
    }

    @Bean
    public HealthIndicator embedHealthIndicator(EmbedHealth health) {
        return health::toHealth;
    }
}
