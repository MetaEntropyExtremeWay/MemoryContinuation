package com.meew.service.embed.impl;

import com.meew.service.embed.EmbeddingClient;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容 /embeddings 实现（Qwen3-Embedding 自部署 / 云 API 均走此口径）。
 * embedBatch 一次 HTTP 调用（省往返），响应按 index 归位。
 *
 * HTTP 层用 JDK HttpClient（自带按源连接池、keep-alive 跟随服务端）——
 * 启动探活建立的连接可跨调用复用，首个真实查询不再重复付 DNS/TLS 握手；
 * 此前 HttpURLConnection 的 keep-alive 缓存默认仅 ~5s，探活只有配置校验价值。
 *
 * dimensions（>0 随请求发送）：云 API 多档维度模型（如百炼）服务端缺省维度与库列
 * 不一致，须显式指定；0 = 缺省不发送（自部署口径：服务端默认即目标维度）。
 * 不做维度校验的兜底不变：memories_vec 的 VECTOR(2560) 由 PG 强制，异维插入即报错 →
 * 事件走失败路径（换模型须新 migration + 全量重建，设计既定）；探活期先行校验。
 */
public final class OpenAiEmbeddingClient implements EmbeddingClient {

    private final RestClient http;
    private final String model;
    private final int dimensions;

    public OpenAiEmbeddingClient(String baseUrl, String apiKey, String model, int timeoutMs, int dimensions) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("lmg.mem.embed.base-url is required for provider=openai");
        }
        if (model == null || model.isBlank()) {
            throw new IllegalStateException("lmg.mem.embed.model is required for provider=openai");
        }
        HttpClient jdk = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(timeoutMs);
        this.http = RestClient.builder()
                .baseUrl(baseUrl.strip())
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.AUTHORIZATION,
                        "Bearer " + (apiKey == null ? "" : apiKey.strip()))
                .build();
        this.model = model.strip();
        this.dimensions = dimensions;
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public float[] embed(String text) {
        return embedBatch(List.of(text)).get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts.isEmpty()) {
            return List.of();
        }
        Map<String, Object> body = dimensions > 0
                ? Map.of("model", model, "input", texts, "dimensions", dimensions)
                : Map.of("model", model, "input", texts);
        EmbeddingsResponse resp = http.post().uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve().body(EmbeddingsResponse.class);
        if (resp == null || resp.data() == null || resp.data().size() != texts.size()) {
            throw new IllegalStateException("embeddings response size mismatch for model " + model);
        }
        float[][] out = new float[texts.size()][];
        for (Item it : resp.data()) {
            if (it.index() < 0 || it.index() >= out.length || out[it.index()] != null) {
                throw new IllegalStateException("bad/duplicate embedding index: " + it.index());
            }
            List<Float> e = it.embedding();
            float[] v = new float[e.size()];
            for (int i = 0; i < v.length; i++) {
                v[i] = e.get(i);
            }
            out[it.index()] = v;
        }
        List<float[]> result = new ArrayList<>(out.length);
        for (float[] v : out) {
            if (v == null) {
                throw new IllegalStateException("missing embedding in response");
            }
            result.add(v);
        }
        return result;
    }

    // OpenAI 兼容响应（仅取用到的字段）
    record EmbeddingsResponse(List<Item> data) {}

    record Item(int index, List<Float> embedding) {}
}
