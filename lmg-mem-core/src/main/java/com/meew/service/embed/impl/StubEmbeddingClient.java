package com.meew.service.embed.impl;

import com.meew.service.embed.EmbeddingClient;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * 确定性 hash 向量（开发期 stub）：SHA-256 派生 2560 维并归一化为单位长度。
 *
 * 性质（测试锁定）：同文本恒同向量、跨 JVM 实例/重启不变（对账与测试可复现）；
 * 异文本近似正交（SHA 雪崩 + 高维）。无语义——召回 / 融合 / 排序逻辑全可测，
 * 召回质量验收依赖真模型（换模型走 migration + 全量重建）。
 * 维度锁 2560 与 memories_vec 表一致。
 */
public final class StubEmbeddingClient implements EmbeddingClient {

    public static final int DIM = 2560;
    public static final String MODEL = "stub-hash-2560";

    @Override
    public String model() {
        return MODEL;
    }

    @Override
    public float[] embed(String text) {
        byte[] seed = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        float[] v = new float[DIM];
        int filled = 0;
        long round = 0;
        while (filled < DIM) {
            MessageDigest md = sha256();
            md.update(seed);
            md.update(ByteBuffer.allocate(8).putLong(round).array()); // 轮次混入，流式扩维
            byte[] d = md.digest(); // 32B → 8 floats
            for (int i = 0; i + 4 <= d.length && filled < DIM; i += 4) {
                v[filled++] = toFloat(d, i);
            }
            round++;
        }
        normalize(v);
        return v;
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (String t : texts) {
            out.add(embed(t));
        }
        return out;
    }

    /** 4 字节大端 → [-1, 1] 浮点。 */
    private static float toFloat(byte[] d, int off) {
        int bits = ((d[off] & 0xFF) << 24) | ((d[off + 1] & 0xFF) << 16)
                | ((d[off + 2] & 0xFF) << 8) | (d[off + 3] & 0xFF);
        return bits / (float) Integer.MAX_VALUE;
    }

    private static void normalize(float[] v) {
        double sum = 0;
        for (float x : v) {
            sum += (double) x * x;
        }
        float n = (float) Math.sqrt(sum);
        if (n > 0) {
            for (int i = 0; i < v.length; i++) {
                v[i] /= n;
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
