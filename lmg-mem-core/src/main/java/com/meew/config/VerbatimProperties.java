package com.meew.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Set;

/**
 * 原文层（verbatim）域配置（前缀 lmg.mem.verbatim）。原文层生命周期自管
 * （TTL 硬删，不进条目面 activation sweep——两类两物）；读窗单源在此：
 * 请求不传 scope（产品客户端的常态）与参数被锁时的生效窗 = {@code scope} 配置值，
 * env 可调（LMG_MEM_VERBATIM_*）。
 *
 * @param gcEnabled       TTL 清扫调度开关（关 = 配置即断路器；写入 / 检索不受影响）
 * @param gcIntervalMs    清扫轮询间隔
 * @param gcInitialDelayMs 首轮延迟（避开启动高峰）
 * @param ttlMs           过期阈值：created_at 距今超过即硬删。锚 created_at
 *                        （服务端写入口径）而非 ts——ts 客户端可带原会话时刻
 *                        （回放 / 补写），锚 ts 会让补写语料写入即过期
 * @param scope           读窗缺省：self 本会话 / descendants 子树 / auto 按锚层定
 *                        （session 锚 → 挂靠 project 子树跨会话，其余层 → 自身子树）。
 *                        非法值启动即拒（配置 typo 不允许静默跑错窗）
 * @param scopeLock       关掉请求级 scope 参数：true 后谁传什么值都不起作用
 *                        （不生效、不校验），一律按 scope 配置走——服务端对读窗的
 *                        唯一裁决权；产品客户端从不传 scope，本锁针对显式选面的
 *                        调用方（bench 等）
 * @param fusion          检索评分融合形态：weighted（缺省）两路加权和 =
 *                        vectorWeight×向量相似度 + fulltextWeight×词面包含率；
 *                        max 两路取优（旧形态回拨位——单一强路即成立）。
 *                        非法值启动即拒（同 scope 纪律）
 * @param vectorWeight    weighted 形态向量路权重（缺省 0.40）
 * @param fulltextWeight  weighted 形态词面路权重（缺省 0.60——词面是包含率信号，
 *                        长行对常见词项系统性高命中，加权和按权重封顶、两路证据
 *                        都进排序；max 形态不消费）
 * @param clusterEnabled  语义聚团调度开关（关 = 配置即断路器 + 测试隔离位——
 *                        后台 sweep 与直调测试竞态时关掉；写 / 检索不受影响，
 *                        检索附带面按行内既有 engram 走）
 * @param clusterIntervalMs 聚团轮询间隔（脏会话扫描周期；缺省 30s——聚团滞后
 *                        秒-分钟级可容，检索主路不等它）
 * @param clusterInitialDelayMs 首轮延迟（避开启动高峰）
 * @param cluster          聚团四参数（缺省 = 上游原参 = 对拍基线；
 *                        调参即离开 bench 验证形态）
 */
@ConfigurationProperties(prefix = "lmg.mem.verbatim")
public record VerbatimProperties(Boolean gcEnabled, Long gcIntervalMs, Long gcInitialDelayMs, Long ttlMs,
                                 String scope, Boolean scopeLock,
                                 String fusion, Double vectorWeight, Double fulltextWeight,
                                 Boolean clusterEnabled, Long clusterIntervalMs, Long clusterInitialDelayMs,
                                 Cluster cluster) {

    private static final Set<String> SCOPES = Set.of("self", "descendants", "auto");
    private static final Set<String> FUSIONS = Set.of("weighted", "max");

    public VerbatimProperties {
        if (gcEnabled == null) gcEnabled = true;
        if (gcIntervalMs == null || gcIntervalMs <= 0) gcIntervalMs = 3_600_000L;
        if (gcInitialDelayMs == null || gcInitialDelayMs < 0) gcInitialDelayMs = 60_000L;
        if (ttlMs == null || ttlMs <= 0) ttlMs = 2_592_000_000L; // 30 天
        if (scope == null || scope.isBlank()) scope = "auto";
        if (!SCOPES.contains(scope)) {
            throw new IllegalStateException(
                    "lmg.mem.verbatim.scope must be one of " + SCOPES + ", got: " + scope);
        }
        if (scopeLock == null) scopeLock = false;
        if (fusion == null || fusion.isBlank()) fusion = "weighted";
        if (!FUSIONS.contains(fusion)) {
            throw new IllegalStateException(
                    "lmg.mem.verbatim.fusion must be one of " + FUSIONS + ", got: " + fusion);
        }
        if (vectorWeight == null) vectorWeight = 0.40;
        if (fulltextWeight == null) fulltextWeight = 0.60;
        if (vectorWeight < 0 || vectorWeight > 1 || fulltextWeight < 0 || fulltextWeight > 1) {
            throw new IllegalStateException(
                    "lmg.mem.verbatim weights must be within [0,1], got vector: "
                            + vectorWeight + ", fulltext: " + fulltextWeight);
        }
        if (clusterEnabled == null) clusterEnabled = true;
        if (clusterIntervalMs == null || clusterIntervalMs <= 0) clusterIntervalMs = 30_000L;
        if (clusterInitialDelayMs == null || clusterInitialDelayMs < 0) clusterInitialDelayMs = 60_000L;
        if (cluster == null) cluster = new Cluster(null, null, null, null);
    }

    /**
     * 聚团算法四参数（lmg.mem.verbatim.cluster.*）。缺省 = 上游原参
     * （k=7 候选边、m=7 团软上限、lookback=49 回看窗、minChars=1 非空即参与）
     * = 对拍基线；调参即改变聚团形态、离开 bench 验证形态。
     * 非法值启动即拒（同 weights 纪律——配置 typo 不静默跑错团）。
     */
    public record Cluster(Integer k, Integer maxSize, Integer lookback, Integer minChars) {

        public Cluster {
            if (k == null) k = 7;
            if (maxSize == null) maxSize = 7;
            if (lookback == null) lookback = 49;
            if (minChars == null) minChars = 1;
            if (k < 1 || maxSize < 1 || lookback < 1 || minChars < 0) {
                throw new IllegalStateException(
                        "lmg.mem.verbatim.cluster params must be k>=1, maxSize>=1, lookback>=1, minChars>=0, "
                                + "got: " + k + "/" + maxSize + "/" + lookback + "/" + minChars);
            }
        }
    }
}
