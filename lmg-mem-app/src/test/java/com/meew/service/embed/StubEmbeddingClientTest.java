package com.meew.service.embed;

import com.meew.service.embed.impl.StubEmbeddingClient;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 纯逻辑单测：stub 向量的确定性与形状（不起 Spring、不碰库）。 */
public class StubEmbeddingClientTest {

    private final StubEmbeddingClient client = new StubEmbeddingClient();

    @Test
    void sameTextSameVector() {
        assertThat(client.embed("user prefers concise answers"))
                .containsExactly(client.embed("user prefers concise answers"));
    }

    @Test
    void deterministicAcrossInstances() { // 跨"重启"确定性：新实例同文本同向量
        assertThat(new StubEmbeddingClient().embed("stable across instances"))
                .containsExactly(client.embed("stable across instances"));
    }

    @Test
    void dimensionIs2560() {
        assertThat(client.embed("dims")).hasSize(2560);
        assertThat(client.model()).isEqualTo("stub-hash-2560");
    }

    @Test
    void unitLength() {
        float[] v = client.embed("normalized");
        double norm = 0;
        for (float x : v) {
            norm += (double) x * x;
        }
        assertThat(Math.sqrt(norm)).isCloseTo(1.0, within(1e-4));
    }

    @Test
    void differentTextsNearOrthogonal() { // 单位向量点积 ≈ 余弦相似度，高维随机应近 0
        float[] a = client.embed("alpha text");
        float[] b = client.embed("beta text");
        double dot = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
        }
        assertThat(Math.abs(dot)).isLessThan(0.1);
    }

    @Test
    void batchMatchesSingle() {
        List<float[]> batch = client.embedBatch(List.of("x1", "x2"));
        assertThat(batch).hasSize(2);
        assertThat(batch.get(0)).containsExactly(client.embed("x1"));
        assertThat(batch.get(1)).containsExactly(client.embed("x2"));
    }

    @Test
    void nullAndEmptyTextSafe() {
        assertThat(client.embed(null)).hasSize(2560);
        assertThat(client.embed("")).hasSize(2560);
        // null 与 "" 都是"无内容"，同种子 → 同向量（impl 语义，锁定防漂移）
        assertThat(client.embed(null)).containsExactly(client.embed(""));
    }
}
