package com.meew.service.embed;

import java.util.List;

/**
 * 向量化 SPI（设计"接口先行、实现可换"）：stub（确定性 hash，开发期缺省）与
 * openai（OpenAI 兼容 HTTP，真实现）二实现，经 LMG_MEM_EMBED_PROVIDER 选择。
 * model() 写入 memories.emb_model，供换模型时对账全量重建。
 */
public interface EmbeddingClient {

    /** 实现标识（写入 emb_model 列）。 */
    String model();

    float[] embed(String text);

    List<float[]> embedBatch(List<String> texts);
}
