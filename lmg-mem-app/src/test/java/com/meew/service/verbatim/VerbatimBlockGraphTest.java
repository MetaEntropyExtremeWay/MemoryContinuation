package com.meew.service.verbatim;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 块图算法 fixture 对拍：golden = 基准 TS 版（benchmark 移植源）同输入跑出的
 * 划分 / 团序 / 森林边序 / 剪枝记录——同输入必须同输出（tie-break 三处钉死的
 * 逐处验证：候选边 j 降序、森林等分保生成序、剪枝等分取首个）。小整数向量的
 * 余弦两侧逐位一致，平手路径由构造触发；真实嵌入的数值 parity 归对拍闸门
 * （VerbatimClusterParityTest），不在此测。
 */
class VerbatimBlockGraphTest {

    private static void assertCluster(String name, double[][] emb, int[] charLens,
                                      VerbatimBlockGraph.Params p,
                                      int[][] clusters, int[] labels,
                                      int[][] kept, double[][] dendro) {
        VerbatimBlockGraph.Result r = VerbatimBlockGraph.cluster(emb, charLens, p);
        assertArrayEquals(labels, r.labels(), name + " labels");
        assertEquals(clusters.length, r.clusters().size(), name + " cluster count");
        for (int c = 0; c < clusters.length; c++) {
            assertIterableEquals(
                    java.util.Arrays.stream(clusters[c]).boxed().toList(),
                    r.clusters().get(c), name + " cluster[" + c + "]");
        }
        assertEquals(kept.length, r.clusters().isEmpty() ? 0 : forestSize(r), name + " kept edge count");
        // 森林边与剪枝记录经全流程校验：kept = 森林减剪枝集，序敏感
        VerbatimBlockGraph.Candidates cand = VerbatimBlockGraph.topkBackEdges(emb, charLens, p);
        List<VerbatimBlockGraph.Edge> forest = VerbatimBlockGraph.maxSpanningForest(cand.edges(), emb.length);
        VerbatimBlockGraph.Pruned pr = VerbatimBlockGraph.pruneToClusters(forest, emb.length, p.maxSize());
        assertEquals(kept.length, pr.kept().size(), name + " kept size");
        for (int e = 0; e < kept.length; e++) {
            assertArrayEquals(kept[e], new int[]{pr.kept().get(e).i(), pr.kept().get(e).j()},
                    name + " kept[" + e + "]");
        }
        assertEquals(dendro.length, pr.dendro().size(), name + " dendro size");
        for (int e = 0; e < dendro.length; e++) {
            assertEquals(dendro[e][0], pr.dendro().get(e).i(), name + " dendro[" + e + "].i");
            assertEquals(dendro[e][1], pr.dendro().get(e).j(), name + " dendro[" + e + "].j");
            assertEquals(dendro[e][2], pr.dendro().get(e).sim(), name + " dendro[" + e + "].sim");
        }
    }

    private static int forestSize(VerbatimBlockGraph.Result r) {
        return r.clusters().stream().mapToInt(List::size).sum() - r.clusterCount(); // 树边数 = n - 分量数
    }

    @Test
    void f1TwoTopicInterleaved() {
        // 两话题交错（A=[1,0] 行、B=[0,1] 行），缺省参数：语义跨时间聚团；
        // 剪掉的 (2,1) sim=0 是跨话题桥——两类中间的零相似边先被森林拿去连通、
        // 再被超限剪枝拆回
        double[][] emb = {
                {1, 0}, {1, 0}, {0, 1}, {1, 0}, {0, 1},
                {0, 1}, {1, 0}, {0, 1}, {1, 0}, {0, 1}};
        assertCluster("F1", emb, new int[]{10, 10, 10, 10, 10, 10, 10, 10, 10, 10},
                VerbatimBlockGraph.Params.upstreamDefaults(),
                new int[][]{{0, 1, 3, 6, 8}, {2, 4, 5, 7, 9}},
                new int[]{0, 0, 1, 0, 1, 1, 0, 1, 0, 1},
                new int[][]{{1, 0}, {3, 1}, {4, 2}, {5, 4}, {6, 3}, {7, 5}, {8, 6}, {9, 7}},
                new double[][]{{2, 1, 0}});
    }

    @Test
    void f2PruneTiesTakeFirst() {
        // 9 条全同向量（sim 全 1.0）：链超限 m=7，两轮剪枝、等分恒取列表首个
        double[][] emb = new double[9][];
        java.util.Arrays.setAll(emb, x -> new double[]{1, 0});
        int[] lens = new int[9];
        java.util.Arrays.fill(lens, 5);
        assertCluster("F2", emb, lens,
                VerbatimBlockGraph.Params.upstreamDefaults(),
                new int[][]{{0}, {1}, {2, 3, 4, 5, 6, 7, 8}},
                new int[]{0, 1, 2, 2, 2, 2, 2, 2, 2},
                new int[][]{{3, 2}, {4, 3}, {5, 4}, {6, 5}, {7, 6}, {8, 7}},
                new double[][]{{1, 0, 1}, {2, 1, 1}});
    }

    @Test
    void f3CandidateTieJDescending() {
        // b2 对 b0/b1 余弦同为 1/sqrt(2)（逐位一致平手），k=1 只留 j=1；
        // 错取 j=0 会让森林丢 (2,1) 边、分团从 [[0,1,2,3]] 变 [[0,1],[2,3]]
        double[][] emb = {{1, 0}, {1, 0}, {1, 1}, {1, 1}};
        assertCluster("F3", emb, new int[]{3, 3, 3, 3},
                new VerbatimBlockGraph.Params(1, 7, 49, 1),
                new int[][]{{0, 1, 2, 3}},
                new int[]{0, 0, 0, 0},
                new int[][]{{1, 0}, {3, 2}, {2, 1}},
                new double[][]{});
    }

    @Test
    void f4LookbackAndEmptyTextSingleton() {
        // lookback=2 允许跨一步建边（同话题隔 2 相连）；空文本块不入图——
        // 批路径下独居成团（非挂靠），labels 无缺口
        double[][] emb = {{1, 0}, {0, 1}, {1, 0}, {0, 1}, {1, 0}, {1, 0}};
        assertCluster("F4", emb, new int[]{4, 4, 4, 4, 4, 0},
                new VerbatimBlockGraph.Params(1, 3, 2, 1),
                new int[][]{{0, 2, 4}, {1, 3}, {5}},
                new int[]{0, 1, 0, 1, 0, 2},
                new int[][]{{2, 0}, {3, 1}, {4, 2}},
                new double[][]{{1, 0, 0}});
    }

    @Test
    void nullVectorRowsNeverJoin() {
        // 服务层语义（TS 版无此面）：无向量行（未向量化 / 失败）以 null 入场——
        // 不参与建边，独居成团；目标团号由 service 侧清空，labels 仍全覆盖
        double[][] emb = {{1, 0}, null, {1, 0}, null};
        VerbatimBlockGraph.Result r = VerbatimBlockGraph.cluster(
                emb, new int[]{5, 5, 5, 5}, VerbatimBlockGraph.Params.upstreamDefaults());
        assertArrayEquals(new int[]{0, 1, 0, 2}, r.labels());
        assertIterableEquals(List.of(0, 2), r.clusters().get(0));
        assertIterableEquals(List.of(1), r.clusters().get(1));
        assertIterableEquals(List.of(3), r.clusters().get(2));
    }

    @Test
    void singleBlockAndCosineGuard() {
        VerbatimBlockGraph.Result r = VerbatimBlockGraph.cluster(
                new double[][]{{1, 2, 3}}, new int[]{9}, VerbatimBlockGraph.Params.upstreamDefaults());
        assertEquals(1, r.clusterCount());
        assertIterableEquals(List.of(0), r.clusters().get(0));
        assertEquals(0, VerbatimBlockGraph.cosine(new double[]{0, 0}, new double[]{1, 1}));
        assertEquals(1.0, VerbatimBlockGraph.cosine(new double[]{2, 0}, new double[]{5, 0}));
        assertEquals(0.0, VerbatimBlockGraph.cosine(new double[]{1, 0}, new double[]{0, 1}));
    }

    @Test
    void paramsValidation() {
        assertThrows(IllegalArgumentException.class, () -> new VerbatimBlockGraph.Params(0, 7, 49, 1));
        assertThrows(IllegalArgumentException.class, () -> new VerbatimBlockGraph.Params(7, 0, 49, 1));
        assertThrows(IllegalArgumentException.class, () -> new VerbatimBlockGraph.Params(7, 7, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new VerbatimBlockGraph.Params(7, 7, 49, -1));
        assertEquals(new VerbatimBlockGraph.Params(7, 7, 49, 1),
                VerbatimBlockGraph.Params.upstreamDefaults());
    }
}
