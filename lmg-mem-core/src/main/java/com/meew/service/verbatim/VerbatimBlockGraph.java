package com.meew.service.verbatim;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 原文行语义聚团（块图批版四步）：top-k 时序相似边 → 最大生成森林（Kruskal）→
 * 最弱边剪枝成团 → 空块挂靠。域 = 单会话 context 全体行按 (context_id, seq) 序，
 * u/a 行混序语义聚——角色不进算法（问答对同团靠内容相近，不靠配对关系）。
 *
 * <p>语义单源：上游 bionic 引擎的块图批版（graph.py），数值与 tie-break 逐处对齐
 * 其基准 TS 移植——对拍 fixture 单测（同输入同输出）与对拍闸门双锁定，
 * 改动本类前先过两道验收。移植纪律三处对齐点：
 * <ul>
 * <li>候选边排序 (sim 降序, j 降序)——上游元组整体降序里 j 大者优先；
 * <li>森林边按 sim 稳定排序——等分保持生成序（候选边生成序 = i 升序、同 i 内
 *     候选序），等分下不重排；
 * <li>剪枝取最弱边等分取列表首个（上游 min 同款）。
 * </ul>
 *
 * <p>数值口径：cosine 与基准逐步同式（顺序累加 dot / 两个范数、min 长度、零向量
 * 守卫返 0、{@code dot / sqrt(na*nb)}）——IEEE 双精度同序同式即逐位一致；向量取
 * 自 verbatim_vec 已存值（float 存储、读取即精确），不重算嵌入。
 *
 * <p>设计依据（上游同款）：lookback=49（7 倍 k）把余弦成本压成 O(n·lookback·d)
 * 线性；边只指向更早块（行文序 = 拓扑序，天然无环）；m = 团规模软上限（米勒
 * 7±2 中数——下钻成员一次被消费，容量对齐人类工作记忆）；剪枝 = single-linkage
 * 分裂聚类，被剪边是团间桥；空文本块不参与建边、挂时间相邻团。
 * attachOrphans 在批路径下恒为恒等——pruneToClusters 的连通分量覆盖全部节点
 * （孤立节点也是单元素分量），labels 无缺口可补；挂靠只在非 join 块（空文本）
 * 存在时有意义，忠实保留以对齐上游。
 */
public final class VerbatimBlockGraph {

    private VerbatimBlockGraph() {}

    /** 聚团四参数（lmg.mem.verbatim.cluster.*；缺省 = 上游原参 = 对拍基线）。 */
    public record Params(int k, int maxSize, int lookback, int minChars) {
        public Params {
            if (k < 1 || maxSize < 1 || lookback < 1 || minChars < 0) {
                throw new IllegalArgumentException(
                        "cluster params must be k>=1, maxSize>=1, lookback>=1, minChars>=0, got: "
                                + k + "/" + maxSize + "/" + lookback + "/" + minChars);
            }
        }

        /** 上游缺省：k=7 候选边、团软上限 7、回看 49、非空即参与（min_chars=1）。 */
        public static Params upstreamDefaults() {
            return new Params(7, 7, 49, 1);
        }
    }

    /** 候选边：i 指向更早块 j（i > j），sim = 余弦相似度。 */
    public record Edge(int i, int j, double sim) {}

    /** topkBackEdges 产出：候选边全集 + 参与建边掩码（charLens ≥ minChars）。 */
    public record Candidates(List<Edge> edges, boolean[] join) {}

    /** pruneToClusters 产出：团划分（团序按首块时间）、保留边、剪枝记录（可回放）。 */
    public record Pruned(List<List<Integer>> clusters, List<Edge> kept, List<Edge> dendro) {}

    /** attachOrphans 产出：块下标 → 团下标 + 最终团划分。 */
    public record Attached(int[] labels, List<List<Integer>> clusters) {}

    /** 全流程产出：labels（块下标 → 团下标，团序按首块时间）。 */
    public record Result(int[] labels, List<List<Integer>> clusters) {
        public int clusterCount() {
            return clusters.size();
        }
    }

    /** 块图全流程（上游 build_block_clusters 对应物）。emb / charLens 按行序对齐。 */
    public static Result cluster(double[][] emb, int[] charLens, Params p) {
        int n = emb.length;
        Candidates c = topkBackEdges(emb, charLens, p);
        List<Edge> forest = maxSpanningForest(c.edges(), n);
        Pruned pr = pruneToClusters(forest, n, p.maxSize());
        Attached at = attachOrphans(pr.clusters(), n, c.join());
        return new Result(at.labels(), at.clusters());
    }

    /** 块 i 只与前 lookback 块（最近窗口）算余弦，取 top-k 候选边（i 升序生成）。
     *  参与建边 = 有向量且 charLens ≥ minChars（上游按文本门控；服务层取数时
     *  无向量行（未向量化 / 失败）以 null 向量入场，一并挡在建边外——挂靠段
     *  时间相邻团承接）。 */
    public static Candidates topkBackEdges(double[][] emb, int[] charLens, Params p) {
        int n = emb.length;
        boolean[] join = new boolean[n];
        for (int x = 0; x < n; x++) {
            join[x] = emb[x] != null && emb[x].length > 0 && charLens[x] >= p.minChars();
        }
        List<Edge> edges = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!join[i]) {
                continue;
            }
            int lo = Math.max(0, i - p.lookback());
            // 候选 (sim, j)：sim 降序、等分 j 降序（上游元组整体降序同款）
            List<double[]> cand = new ArrayList<>();
            for (int j = lo; j < i; j++) {
                if (!join[j]) {
                    continue;
                }
                cand.add(new double[]{cosine(emb[i], emb[j]), j});
            }
            cand.sort((a, b) -> {
                int bySim = Double.compare(b[0], a[0]);
                return bySim != 0 ? bySim : Double.compare(b[1], a[1]);
            });
            int take = Math.min(p.k(), cand.size());
            for (int t = 0; t < take; t++) {
                edges.add(new Edge(i, (int) cand.get(t)[1], cand.get(t)[0]));
            }
        }
        return new Candidates(edges, join);
    }

    /**
     * 余弦相似度——与基准逐步同式：顺序累加 dot / na / nb（min 长度），零向量
     * 守卫返 0（真实嵌入恒非零，防御位），{@code dot / sqrt(na*nb)}。
     */
    public static double cosine(double[] a, double[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0;
        }
        return dot / Math.sqrt(na * nb);
    }

    /** 候选边降序贪心 + union-find（路径减半）→ 最大生成森林；等分稳定保生成序。 */
    public static List<Edge> maxSpanningForest(List<Edge> edges, int n) {
        int[] parent = new int[n];
        for (int x = 0; x < n; x++) {
            parent[x] = x;
        }
        List<Edge> sorted = new ArrayList<>(edges);
        sorted.sort((a, b) -> Double.compare(b.sim(), a.sim())); // TimSort 稳定 ⇒ 等分保序
        List<Edge> sel = new ArrayList<>();
        for (Edge e : sorted) {
            int ri = find(parent, e.i());
            int rj = find(parent, e.j());
            if (ri != rj) {
                parent[ri] = rj;
                sel.add(e);
            }
        }
        return sel;
    }

    /** 连通分量（含孤立单元素分量；分量内升序；分量按发现序 = 最小节点升序）。 */
    public static List<List<Integer>> components(List<Edge> edgeList, int n) {
        List<Set<Integer>> adj = new ArrayList<>(n);
        for (int x = 0; x < n; x++) {
            adj.add(new LinkedHashSet<>());
        }
        for (Edge e : edgeList) {
            adj.get(e.i()).add(e.j());
            adj.get(e.j()).add(e.i());
        }
        boolean[] seen = new boolean[n];
        List<List<Integer>> comps = new ArrayList<>();
        for (int x = 0; x < n; x++) {
            if (seen[x]) {
                continue;
            }
            Deque<Integer> stack = new ArrayDeque<>();
            List<Integer> comp = new ArrayList<>();
            seen[x] = true;
            stack.push(x);
            while (!stack.isEmpty()) {
                int u = stack.pop();
                comp.add(u);
                for (int v : adj.get(u)) {
                    if (!seen[v]) {
                        seen[v] = true;
                        stack.push(v);
                    }
                }
            }
            comp.sort(Integer::compareTo);
            comps.add(comp);
        }
        return comps;
    }

    /**
     * 逐剪超限分量内的最弱边，直到所有连通分量 ≤ maxSize（single-linkage 分裂）；
     * 等分取列表首个（上游 min 同款）。每轮重算分量——被剪边可能让多个分量回限。
     */
    public static Pruned pruneToClusters(List<Edge> forestEdges, int n, int maxSize) {
        List<Edge> cur = new ArrayList<>(forestEdges);
        List<Edge> dendro = new ArrayList<>();
        for (;;) {
            List<List<Integer>> comps = components(cur, n);
            Set<Integer> overNodes = new LinkedHashSet<>();
            for (List<Integer> c : comps) {
                if (c.size() > maxSize) {
                    overNodes.addAll(c);
                }
            }
            if (overNodes.isEmpty()) {
                break;
            }
            List<Edge> inner = new ArrayList<>();
            for (Edge e : cur) {
                if (overNodes.contains(e.i()) && overNodes.contains(e.j())) {
                    inner.add(e);
                }
            }
            if (inner.isEmpty()) {
                break; // 防御：超限分量必含内部边，不可达（连通分量 size>1 边数 ≥ size-1）
            }
            Edge weakest = inner.get(0);
            for (Edge e : inner) {
                if (e.sim() < weakest.sim()) {
                    weakest = e;
                }
            }
            cur.remove(cur.indexOf(weakest)); // (i, j) 全局唯一，值等即同一对象位
            dendro.add(weakest);
        }
        List<List<Integer>> clusters = new ArrayList<>(components(cur, n));
        clusters.sort((a, b) -> Integer.compare(a.get(0), b.get(0))); // 分量内升序 ⇒ 首元素即最小
        return new Pruned(clusters, cur, dendro);
    }

    /** 未参与建边的块（空文本）挂时间相邻团（同距先看前邻再看后邻）；批路径下
     *  恒为恒等（分量覆盖全部节点），忠实保留对齐上游。收尾统一重排：成员升序、
     *  团按首块时间、labels 重建。 */
    public static Attached attachOrphans(List<List<Integer>> clustersIn, int n, boolean[] joinMask) {
        List<List<Integer>> clusters = new ArrayList<>();
        for (List<Integer> c : clustersIn) {
            List<Integer> copy = new ArrayList<>(c);
            clusters.add(copy);
        }
        int[] labels = new int[n];
        java.util.Arrays.fill(labels, -1);
        for (int ci = 0; ci < clusters.size(); ci++) {
            for (int x : clusters.get(ci)) {
                labels[x] = ci;
            }
        }
        for (int x = 0; x < n; x++) {
            if (labels[x] != -1) {
                continue;
            }
            int near = -1;
            for (int d = 1; d < n; d++) {
                if (x - d >= 0 && labels[x - d] != -1) {
                    near = labels[x - d];
                    break;
                }
                if (x + d < n && labels[x + d] != -1) {
                    near = labels[x + d];
                    break;
                }
            }
            if (near < 0) {
                List<Integer> solo = new ArrayList<>();
                solo.add(x);
                clusters.add(solo);
                labels[x] = clusters.size() - 1;
            } else {
                clusters.get(near).add(x);
                labels[x] = near;
            }
        }
        for (List<Integer> comp : clusters) {
            comp.sort(Integer::compareTo);
        }
        clusters.sort((a, b) -> Integer.compare(a.get(0), b.get(0)));
        int[] rebuilt = new int[n];
        java.util.Arrays.fill(rebuilt, -1);
        for (int ci = 0; ci < clusters.size(); ci++) {
            for (int x : clusters.get(ci)) {
                rebuilt[x] = ci;
            }
        }
        return new Attached(rebuilt, clusters);
    }

    /** union-find find（路径减半——上游同款）。 */
    private static int find(int[] parent, int x0) {
        int x = x0;
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }
}
