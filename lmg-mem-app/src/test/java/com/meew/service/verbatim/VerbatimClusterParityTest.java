package com.meew.service.verbatim;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.StringJoiner;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对拍闸门（port 保真）：Java 重聚与基准 TS 版在**同一批存储向量**上的
 * 划分逐 context 全等——证明算法 port 在真实嵌入几何（近平手 / 边界翻转路径）下
 * 与基准行为一致。输入 = 对拍池 PG 直读（行 + 已存向量）+ TS 版在同一批数据上
 * 预计算的划分文件（benchmark 侧 graph.ts 跑出，canonical 形态：成员升序团、
 * 团按首成员升序）。
 *
 * <p>与冻结 engram 分配（TS 算在灌录侧 float64 原值上）的差是**已量化、非 port
 * 因素**的输入面差：float4 存储量化翻转近平手边——实测绝大多数会话划分不变
 * （~1% 会话个别边界块换团），且 Java 与 TS-on-stored 的差异集合逐一相同
 * （两位实现吃同批向量行为一致）。原值不可重生（embed 走 API，跨调用无位级
 * 保证），故闸门锚 TS-on-stored；对冻结的差异跑时打信息行供对账。
 *
 * <p>env 门控（缺任一即跳过——常规 mvn test 不跑）：
 * LMG_PARITY_JDBC_URL / LMG_PARITY_JDBC_USER / LMG_PARITY_JDBC_PASSWORD /
 * LMG_PARITY_POOL_LABEL（池 project 的 contexts.label——对拍数据集的标签）/
 * LMG_PARITY_PARTITIONS（TS-on-stored 划分文件路径，TSV：context_id\t划分）。
 */
class VerbatimClusterParityTest {

    private static final class PoolRow {
        final int seq;
        final String text;
        final String engram;
        final double[] emb;

        PoolRow(int seq, String text, String engram, double[] emb) {
            this.seq = seq;
            this.text = text;
            this.engram = engram;
            this.emb = emb;
        }
    }

    @Test
    void javaReclusterMatchesTsBaselineOnStoredVectors() throws Exception {
        String url = System.getenv("LMG_PARITY_JDBC_URL");
        String user = System.getenv("LMG_PARITY_JDBC_USER");
        String password = System.getenv("LMG_PARITY_JDBC_PASSWORD");
        String poolLabel = System.getenv("LMG_PARITY_POOL_LABEL");
        String partitionsPath = System.getenv("LMG_PARITY_PARTITIONS");
        Assumptions.assumeTrue(url != null && user != null && password != null && poolLabel != null
                        && partitionsPath != null,
                "parity gate is env-gated (LMG_PARITY_*), skipping");

        Map<String, List<PoolRow>> byContext = new TreeMap<>();
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        try (Connection c = DriverManager.getConnection(url, props);
             PreparedStatement ps = c.prepareStatement("""
                     SELECT m.context_id, m.seq, m.text, m.meta->>'engram' AS engram,
                            v.embedding::text AS vec
                     FROM memories_verbatim m JOIN verbatim_vec v ON v.vb_id = m.vb_id
                     WHERE EXISTS (SELECT 1 FROM contexts cp
                                   WHERE cp.label = ?
                                     AND m.context_id LIKE cp.context_id || '/s%')
                     ORDER BY m.context_id, m.seq""")) {
            ps.setString(1, poolLabel);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String engram = rs.getString("engram");
                    if (engram == null) {
                        // 对拍池行全带团号——null 说明 POOL_LABEL 撞进了非对拍语料
                        throw new IllegalStateException(
                                "row without engram in parity scope: ctx=" + rs.getString("context_id")
                                        + " seq=" + rs.getInt("seq") + " (check LMG_PARITY_POOL_LABEL)");
                    }
                    byContext.computeIfAbsent(rs.getString("context_id"), k -> new ArrayList<>())
                            .add(new PoolRow(rs.getInt("seq"), rs.getString("text"), engram,
                                    parseVec(rs.getString("vec"))));
                }
            }
        }
        assertThat(byContext).as("frozen pool rows matched by POOL_LABEL").isNotEmpty();

        Map<String, String> expected = loadPartitions(Path.of(partitionsPath));
        assertThat(byContext.keySet()).as("gate scope == partition file scope")
                .containsExactlyInAnyOrderElementsOf(expected.keySet());

        List<String> mismatches = new ArrayList<>();
        int frozenDeltas = 0; // 信息行：与冻结 engram 分配的差（float4 量化已知面，不阻断）
        for (Map.Entry<String, List<PoolRow>> e : byContext.entrySet()) {
            List<PoolRow> list = e.getValue();
            double[][] emb = list.stream().map(r -> r.emb).toArray(double[][]::new);
            int[] charLens = list.stream().mapToInt(r -> r.text == null ? 0 : r.text.length()).toArray();
            VerbatimBlockGraph.Result res = VerbatimBlockGraph.cluster(
                    emb, charLens, VerbatimBlockGraph.Params.upstreamDefaults());
            String canonical = canonical(res, list);
            if (!canonical.equals(expected.get(e.getKey()))) {
                mismatches.add(e.getKey() + ": expected=" + expected.get(e.getKey())
                        + " java=" + canonical);
            }
            if (!canonical.equals(canonicalFrozen(list))) {
                frozenDeltas++;
            }
        }
        System.out.println("parity gate: " + byContext.size() + " contexts compared; "
                + "deltas vs frozen engram (informational, float4 quantization): " + frozenDeltas);
        assertThat(mismatches).as("Java vs TS-baseline partition mismatches (%d contexts)",
                byContext.size()).isEmpty();
    }

    /** canonical 划分串：成员升序团、团按首成员升序——与基准侧生成形态逐字符同构。 */
    private static String canonical(VerbatimBlockGraph.Result res, List<PoolRow> list) {
        StringJoiner clustersJoiner = new StringJoiner(",", "[", "]");
        for (List<Integer> members : res.clusters()) {
            StringJoiner cj = new StringJoiner(",", "[", "]");
            for (int x : members) {
                cj.add(String.valueOf(list.get(x).seq));
            }
            clustersJoiner.add(cj.toString());
        }
        return clustersJoiner.toString();
    }

    /** 冻结划分同形态串（信息行用）。 */
    private static String canonicalFrozen(List<PoolRow> list) {
        Map<String, List<Integer>> byEngram = new LinkedHashMap<>();
        for (PoolRow r : list) {
            byEngram.computeIfAbsent(r.engram, k -> new ArrayList<>()).add(r.seq);
        }
        List<List<Integer>> groups = new ArrayList<>(byEngram.values());
        for (List<Integer> g : groups) {
            g.sort(Integer::compareTo);
        }
        groups.sort((a, b) -> Integer.compare(a.get(0), b.get(0)));
        StringJoiner clustersJoiner = new StringJoiner(",", "[", "]");
        for (List<Integer> g : groups) {
            StringJoiner cj = new StringJoiner(",", "[", "]");
            for (int seq : g) {
                cj.add(String.valueOf(seq));
            }
            clustersJoiner.add(cj.toString());
        }
        return clustersJoiner.toString();
    }

    private static Map<String, String> loadPartitions(Path p) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : Files.readAllLines(p)) {
            if (line.isBlank()) {
                continue;
            }
            int tab = line.indexOf('\t');
            if (tab < 0) {
                throw new IllegalStateException("bad partition line (expected TSV): " + line);
            }
            out.put(line.substring(0, tab), line.substring(tab + 1));
        }
        return out;
    }

    private static double[] parseVec(String vecText) {
        String s = vecText.trim();
        s = s.substring(1, s.length() - 1); // '[1.5,2.5]'
        String[] parts = s.split(",");
        double[] out = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Double.parseDouble(parts[i].trim());
        }
        return out;
    }

    static {
        try {
            DriverManager.registerDriver(new Driver()); // 显式装载（绕 SPI 类加载歧义）
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("postgresql driver registration failed", e);
        }
    }
}
