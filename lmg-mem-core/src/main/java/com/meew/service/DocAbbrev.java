package com.meew.service;

/**
 * doc 呈现层头尾截断：头（max − 尾 − 2）+ 「……」+ 尾 128（尾钳 max/4 防小 max 退化；
 * 头 ≤ 0 退化为纯头截）。护栏 / 适用场景常写 doc 尾部，纯头截会把一致性判断面截丢。
 *
 * 只用于 search 命中行与 load-context 资源面行的响应装配——打分 / 准入 / 召回都在全文上
 * 进行，不受此影响；load-context 恒注入区的行与 /memories/get 永不截（前者每回合在场、
 * 要的是完整可用的条款与步骤，后者是全文取回口）。
 *
 * 调用方客户端有同参数同形态的镜像截断实现——改任意一侧（TAIL_CHARS / MARKER /
 * 公式）必须同步另一侧。MARKER 是省略号×2（长度 2）：其长度参与
 * SearchTest.longDocTruncated 的 512 总长断言，源码编码若错长度先炸（响的）。
 */
public final class DocAbbrev {

    private static final int TAIL_CHARS = 128;
    private static final String MARKER = "……";

    private DocAbbrev() {
    }

    public static String abbreviate(String doc, int maxChars) {
        if (doc == null || doc.length() <= maxChars) {
            return doc;
        }
        int tail = Math.min(TAIL_CHARS, maxChars / 4);
        int head = maxChars - tail - MARKER.length();
        if (head <= 0) {
            return doc.substring(0, maxChars);
        }
        return doc.substring(0, head) + MARKER + doc.substring(doc.length() - tail);
    }
}
