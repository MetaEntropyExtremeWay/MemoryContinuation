package com.meew.service.embed;

import com.meew.service.embed.impl.RetryingEmbeddingClient;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 客户端快速重试分类单测：瞬时类错（超时/网络、5xx、429）重试，
 * 永久性错（其余 4xx、形状错）立即上抛；retries=0 关。纯单测，脚本化 fake delegate。
 */
class RetryingEmbeddingClientTest {

    /** 按脚本抛错、耗尽后成功的 delegate；calls 记录实际尝试次数。 */
    static final class Scripted implements EmbeddingClient {
        int calls;
        private final Deque<RuntimeException> errors;

        Scripted(RuntimeException... errors) {
            this.errors = new ArrayDeque<>(List.of(errors));
        }

        @Override public String model() { return "scripted"; }

        @Override public float[] embed(String text) {
            step();
            return new float[]{1f};
        }

        @Override public List<float[]> embedBatch(List<String> texts) {
            step();
            float[] v = new float[]{1f};
            return texts.stream().map(t -> v).toList();
        }

        private void step() {
            calls++;
            if (!errors.isEmpty()) {
                throw errors.poll();
            }
        }
    }

    @Test
    void retriesTransientThenSucceeds() {
        Scripted inner = new Scripted(
                new ResourceAccessException("read timeout"),
                new HttpServerErrorException(org.springframework.http.HttpStatus.BAD_GATEWAY, "upstream"),
                HttpClientErrorException.create(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "rate", null, null, null));
        EmbeddingClient c = new RetryingEmbeddingClient(inner, 3);
        assertThat(c.embedBatch(List.of("a", "b"))).hasSize(2);
        assertThat(inner.calls).isEqualTo(4); // 3 次瞬时失败 + 1 次成功
    }

    @Test
    void embedSinglePathAlsoRetries() {
        Scripted inner = new Scripted(new ResourceAccessException("connect timeout"));
        EmbeddingClient c = new RetryingEmbeddingClient(inner, 1);
        assertThat(c.embed("x")).hasSize(1);
        assertThat(inner.calls).isEqualTo(2);
    }

    @Test
    void permanent4xxFailsFast() {
        Scripted inner = new Scripted(new HttpClientErrorException(
                org.springframework.http.HttpStatus.UNAUTHORIZED, "bad key"));
        EmbeddingClient c = new RetryingEmbeddingClient(inner, 3);
        assertThatThrownBy(() -> c.embedBatch(List.of("a")))
                .isInstanceOf(HttpClientErrorException.class);
        assertThat(inner.calls).isEqualTo(1); // 不重试
    }

    @Test
    void shapeErrorFailsFast() {
        Scripted inner = new Scripted(new IllegalStateException("response size mismatch"));
        EmbeddingClient c = new RetryingEmbeddingClient(inner, 3);
        assertThatThrownBy(() -> c.embedBatch(List.of("a")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(inner.calls).isEqualTo(1);
    }

    @Test
    void exhaustedTransientRethrowsLast() {
        Scripted inner = new Scripted(
                new ResourceAccessException("t1"), new ResourceAccessException("t2"));
        EmbeddingClient c = new RetryingEmbeddingClient(inner, 1);
        assertThatThrownBy(() -> c.embedBatch(List.of("a")))
                .isInstanceOf(ResourceAccessException.class)
                .hasMessage("t2"); // 最后一次的异常上抛
        assertThat(inner.calls).isEqualTo(2); // retries=1 → 共两次尝试
    }

    @Test
    void zeroRetriesIsSingleAttempt() {
        Scripted inner = new Scripted(new ResourceAccessException("t"));
        EmbeddingClient c = new RetryingEmbeddingClient(inner, 0);
        assertThatThrownBy(() -> c.embedBatch(List.of("a"))).isInstanceOf(ResourceAccessException.class);
        assertThat(inner.calls).isEqualTo(1);
    }

    @Test
    void modelPassesThrough() {
        assertThat(new RetryingEmbeddingClient(new Scripted(), 2).model()).isEqualTo("scripted");
    }

    @Test
    void negativeRetriesRejected() {
        assertThatThrownBy(() -> new RetryingEmbeddingClient(new Scripted(), -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void transientClassification() {
        assertThat(RetryingEmbeddingClient.transientFailure(new ResourceAccessException("t"))).isTrue();
        assertThat(RetryingEmbeddingClient.transientFailure(new HttpServerErrorException(
                org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR, "boom"))).isTrue();
        assertThat(RetryingEmbeddingClient.transientFailure(
                HttpClientErrorException.create(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "r", null, null, null))).isTrue();
        assertThat(RetryingEmbeddingClient.transientFailure(new HttpClientErrorException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "bad"))).isFalse();
        assertThat(RetryingEmbeddingClient.transientFailure(new IllegalStateException("shape"))).isFalse();
    }

    /**
     * 读超时被 RestClient 包成解析层 RestClientException（"Error while extracting
     * response for type …"，cause=SocketTimeoutException）的实测形态——修复前
     * 分类不命中、读超时从不重试（README 承诺与行为不符的主证）。
     */
    @Test
    void wrappedReadTimeoutIsTransient() {
        RestClientException wrapped = new RestClientException(
                "Error while extracting response for type class com.meew…EmbeddingsResponse "
                        + "and content type [application/octet-stream]",
                new SocketTimeoutException("Read timed out"));
        assertThat(RetryingEmbeddingClient.transientFailure(wrapped)).isTrue();
        // 深层 cause 链同样命中（多层包装不丢判定）
        RestClientException deep = new RestClientException("outer",
                new RuntimeException("middle", new SocketTimeoutException("Read timed out")));
        assertThat(RetryingEmbeddingClient.transientFailure(deep)).isTrue();
        // 无 IOException cause 的解析层异常仍是永久性错，不误重试
        assertThat(RetryingEmbeddingClient.transientFailure(
                new RestClientException("decode failed", new IllegalArgumentException("bad charset")))).isFalse();
        assertThat(RetryingEmbeddingClient.transientFailure(new RestClientException("no cause"))).isFalse();
    }

    @Test
    void retriesWrappedReadTimeoutThenSucceeds() {
        Scripted inner = new Scripted(new RestClientException(
                "Error while extracting response for type …", new SocketTimeoutException("Read timed out")));
        EmbeddingClient c = new RetryingEmbeddingClient(inner, 1);
        assertThat(c.embedBatch(List.of("a"))).hasSize(1);
        assertThat(inner.calls).isEqualTo(2); // 包装读超时 → 第二次尝试成功
    }
}
