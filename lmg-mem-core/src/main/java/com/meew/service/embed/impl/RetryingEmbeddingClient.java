package com.meew.service.embed.impl;

import com.meew.service.embed.EmbeddingClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.util.List;
import java.util.function.Supplier;

/**
 * 客户端快速重试装饰器：仅对瞬时类错立即重试——连接 / 读超时、5xx、429；
 * 其余 4xx（auth / 参数错）与响应形状错（IllegalStateException）是永久性的，
 * 立即上抛不拖调用方。
 *
 * 背景：真端点间歇抖动实证存在（云端 embedding 单次 >20s），无此层时写入路径的
 * 一次瞬时超时即升格 outbox 退避周期（retry_count+1 + 指数退避），5 次耗尽转
 * dead、记忆永久向量不可见；查询路径则单次抖动整路丢语义。立即重试（无 sleep）：
 * 退避归 outbox 管，查询路径要低延迟。retries = 首次之后的额外尝试次数（0=关）。
 */
public final class RetryingEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(RetryingEmbeddingClient.class);

    private final EmbeddingClient delegate;
    private final int retries;

    public RetryingEmbeddingClient(EmbeddingClient delegate, int retries) {
        if (retries < 0) {
            throw new IllegalArgumentException("retries must be >= 0, got " + retries);
        }
        this.delegate = delegate;
        this.retries = retries;
    }

    /** 瞬时错判定（可安全原样重试的类别）；公开静态供测试直验。 */
    public static boolean transientFailure(RuntimeException e) {
        return e instanceof ResourceAccessException
                || e instanceof HttpServerErrorException
                || (e instanceof HttpClientErrorException.TooManyRequests)
                || hasIoCause(e);
    }

    /**
     * cause 链含 IOException → 瞬时。读超时发生在 body 提取阶段时，RestClient 把
     * SocketTimeoutException 包成普通 RestClientException（"Error while extracting
     * response for type …"）而非 ResourceAccessException——实测此形态下仅凭异常类型
     * 分类永不命中、读超时从不重试。IOException 判定与 ResourceAccessException 同源
     * （后者本就是请求执行阶段 IOException 的包装），这里补上提取阶段的同类包装。
     * 限深防 cause 自环（initCause 回指时 getCause 返回自身，无限循环）。
     */
    private static boolean hasIoCause(Throwable e) {
        int depth = 0;
        for (Throwable c = e.getCause(); c != null && c != e && depth < 10; c = c.getCause(), depth++) {
            if (c instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String model() {
        return delegate.model();
    }

    @Override
    public float[] embed(String text) {
        return withRetry(() -> delegate.embed(text));
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        return withRetry(() -> delegate.embedBatch(texts));
    }

    private <T> T withRetry(Supplier<T> call) {
        RuntimeException last = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                return call.get();
            } catch (RuntimeException e) {
                if (!transientFailure(e) || attempt == retries) {
                    throw e;
                }
                last = e;
                log.debug("embed attempt {}/{} failed (transient), retrying: {}",
                        attempt + 1, retries + 1, e.getMessage());
            }
        }
        throw last; // 不可达（循环必经 return 或 throw），编译器要
    }
}
