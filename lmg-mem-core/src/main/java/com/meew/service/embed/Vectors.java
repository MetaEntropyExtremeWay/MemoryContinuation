package com.meew.service.embed;

/** float[] ↔ pgvector 文本字面量（索引写入与检索查询共用同一格式）。 */
public final class Vectors {

    private Vectors() {}

    /** float[] → pgvector 字面量 '[0.1,0.2,...]'（cast 目标由 SQL 端决定：vector / halfvec）。 */
    public static String literal(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 10).append('[');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }
}
