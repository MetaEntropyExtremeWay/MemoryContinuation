package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 原文层读面与 GC 集成测试：scope 自选检索（self 隔离 / descendants 跨会话）、
 * 时间序拉取（最新 N 升序）、同团附带（读新表、配额缺省 0、scope 同检索面）、
 * TTL 清扫（锚 created_at 而非 ts——回放旧时刻行不过期）、参数校验与审计。
 * 类间共享库：各断言只看自己 context 内的行；每用例收尾排空队列（同 VerbatimBulkTest）。
 * 确定性：向量路是 stub hash（不同文本方向近随机），断言走词面满分（fsim=1.0）
 * 并带 min_score=0.5 隔离向量噪音。
 */
public class VerbatimReadGcTest extends AbstractPgTest {

    private static final long DAY = 86_400_000L;

    @Autowired
    JdbcTemplate db;
    @Autowired
    IndexingService indexing;
    @Autowired
    VerbatimService verbatimSvc;

    /** 独立 context 节点（挂指定父下）。 */
    private String ctx(String parent, String layer) {
        String id = "/vb-rg-" + UUID.randomUUID();
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?, ?, ?, ?, ?)",
                id, parent, layer, id, System.currentTimeMillis());
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<String> bulk(String ctxId, List<Map<String, Object>> rows) {
        Map<String, Object> resp = rest.postForObject(
                "/verbatim/bulk", Map.of("context_id", ctxId, "rows", rows), Map.class);
        return (List<String>) resp.get("vb_ids");
    }

    private Map<String, Object> row(String role, String text, Long ts, Map<String, Object> meta) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("turn_role", role);
        m.put("text", text);
        if (ts != null) {
            m.put("ts", ts);
        }
        if (meta != null) {
            m.put("meta", meta);
        }
        return m;
    }

    /** GET 查询（位置模板变量展开，CJK 参数安全编码）。 */
    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> get(String path, Map<String, Object> params) {
        StringBuilder url = new StringBuilder(path);
        List<Object> vals = new ArrayList<>();
        int i = 0;
        for (Map.Entry<String, Object> e : params.entrySet()) {
            url.append(i == 0 ? "?" : "&").append(e.getKey()).append("={v").append(i).append('}');
            vals.add(String.valueOf(e.getValue()));
            i++;
        }
        return rest.getForEntity(url.toString(), Map.class, vals.toArray());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> searchOk(Map<String, Object> params) {
        ResponseEntity<Map> r = get("/verbatim/search", params);
        assertThat(r.getStatusCode().value()).as("search %s", params).isEqualTo(200);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> recentOk(Map<String, Object> params) {
        ResponseEntity<Map> r = get("/verbatim/recent", params);
        assertThat(r.getStatusCode().value()).as("recent %s", params).isEqualTo(200);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> results(Map<String, Object> resp) {
        return (List<Map<String, Object>>) resp.get("results");
    }

    private List<String> hitTexts(Map<String, Object> resp) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> h : results(resp)) {
            out.add((String) h.get("text"));
        }
        return out;
    }

    @Test
    void searchScopesSelfVersusDescendants() {
        String p = ctx("/root", "project");
        String s1 = ctx(p, "session");
        String s2 = ctx(p, "session");
        bulk(s1, List.of(
                row("user", "周报的分组键要改成部门编码", 1000L, null),
                row("user", "另一话题：数据库迁移清单", 1100L, null)));
        bulk(s2, List.of(row("user", "周报的图表换成折线图", 1200L, null)));

        // self：只见本会话（session 隔离写侧直觉）——显式参数（未锁时 bench 选面可用）
        Map<String, Object> self = searchOk(Map.of(
                "q", "周报", "context_id", s1, "scope", "self", "min_score", "0.5"));
        assertThat(hitTexts(self)).containsExactly("周报的分组键要改成部门编码");

        // descendants（project 起点）：子树闭包跨会话可见——「读时 scope 选择」替代晋升
        Map<String, Object> desc = searchOk(new LinkedHashMap<>(Map.of(
                "q", "周报", "context_id", p, "scope", "descendants", "min_score", "0.5")));
        assertThat(hitTexts(desc)).containsExactlyInAnyOrder(
                "周报的分组键要改成部门编码", "周报的图表换成折线图");

        // 命中行字段：白名单全带、score/matched 外带（词面满分）
        Map<String, Object> first = results(desc).get(0);
        assertThat(first).containsKeys(
                "vb_id", "context_id", "seq", "ts", "turn_role", "text", "meta", "score", "matched");
        assertThat(((Number) first.get("matched")).intValue()).isEqualTo(1);

        // 审计：verbatim-search 留痕（hits = 命中数）
        assertThat(db.queryForObject(
                "SELECT hits FROM audit_log WHERE event = 'verbatim-search' AND context_id = ? ORDER BY id DESC LIMIT 1",
                Integer.class, s1)).isEqualTo(1);

        // 反例：s2 self 查不见 s1 行
        Map<String, Object> s2self = searchOk(Map.of(
                "q", "周报", "context_id", s2, "scope", "self", "min_score", "0.5"));
        assertThat(hitTexts(s2self)).containsExactly("周报的图表换成折线图");
        indexing.processBatch(100); // 收尾排空
    }

    @Test
    void recentPullsLatestAscendingWithCapAndScope() {
        String p = ctx("/root", "project");
        String s1 = ctx(p, "session");
        String s2 = ctx(p, "session");
        bulk(s1, List.of(
                row("assistant", "旧时刻答复行", 1000L, Map.of("engram", "vb-rg-r")),
                row("assistant", "较新答复行", 2000L, null)));
        bulk(s2, List.of(row("user", "中间时刻用户行", 1500L, null)));

        // descendants 全量：升序（旧→新＝回放序）
        Map<String, Object> all = recentOk(Map.of(
                "context_id", p, "scope", "descendants"));
        assertThat(hitTexts(all)).containsExactly("旧时刻答复行", "中间时刻用户行", "较新答复行");

        // limit 截最新 N（仍升序）；score/matched 无 query 语义不出现（NON_NULL 省略）
        Map<String, Object> capped = recentOk(Map.of(
                "context_id", p, "scope", "descendants", "limit", "2"));
        assertThat(hitTexts(capped)).containsExactly("中间时刻用户行", "较新答复行");
        assertThat(results(capped).get(0)).doesNotContainKeys("score", "matched");

        // self：只见本会话；meta 透传
        Map<String, Object> own = recentOk(Map.of("context_id", s1, "scope", "self"));
        assertThat(hitTexts(own)).containsExactly("旧时刻答复行", "较新答复行");
        assertThat(results(own).get(0).get("meta")).isEqualTo(Map.of("engram", "vb-rg-r"));

        // 审计：verbatim-read 留痕
        assertThat(db.queryForObject(
                "SELECT hits FROM audit_log WHERE event = 'verbatim-read' AND context_id = ? ORDER BY id DESC LIMIT 1",
                Integer.class, s1)).isEqualTo(2);
        indexing.processBatch(100); // 收尾排空
    }

    @Test
    void clusterAttachReadsVerbatimTableWithScopeAndQuota() {
        String p = ctx("/root", "project");
        String s1 = ctx(p, "session");
        String s2 = ctx(p, "session");
        // 命中行带团号；同团另两行不含查询词（不进命中、只进附带）；s2 同团行验证 scope
        bulk(s1, List.of(
                row("user", "周报的分组键要改成部门编码", 1000L, Map.of("engram", "vb-rg-c"))));
        bulk(s1, List.of(
                row("user", "无关主题成员行甲", 1100L, Map.of("engram", "vb-rg-c")),
                row("user", "无关主题成员行乙", 1200L, Map.of("engram", "vb-rg-c"))));
        bulk(s2, List.of(
                row("user", "跨会话同团行丙", 1300L, Map.of("engram", "vb-rg-c"))));

        // self + clusters=2：附带读新表（memories_verbatim.meta.engram）、scope 同检索面
        Map<String, Object> self = searchOk(Map.of(
                "q", "周报", "context_id", s1, "scope", "self", "min_score", "0.5", "clusters", "2"));
        assertThat(hitTexts(self)).containsExactly("周报的分组键要改成部门编码");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> clusters = (List<Map<String, Object>>) self.get("clusters");
        assertThat(clusters).hasSize(1);
        assertThat(clusters.get(0).get("cluster")).isEqualTo("vb-rg-c");
        assertThat((List<String>) clusters.get(0).get("docs"))
                .containsExactly("无关主题成员行甲", "无关主题成员行乙"); // 成员序 = (context, seq)；命中行不重附

        // descendants：跨会话同团行进入附带（跨 context 先后序由 (context_id, seq)
        // 决定，context_id 是随机 UUID——只断言成员集合，不假设跨 context 次序）
        Map<String, Object> desc = searchOk(new LinkedHashMap<>(Map.of(
                "q", "周报", "context_id", p, "scope", "descendants", "min_score", "0.5", "clusters", "2")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> descClusters = (List<Map<String, Object>>) desc.get("clusters");
        assertThat((List<String>) descClusters.get(0).get("docs"))
                .containsExactlyInAnyOrder("无关主题成员行甲", "无关主题成员行乙", "跨会话同团行丙");

        // 缺省 0=关、显式 0=关：不附带（字段恒在、空表）
        Map<String, Object> dflt = searchOk(Map.of(
                "q", "周报", "context_id", s1, "min_score", "0.5"));
        assertThat((List<?>) dflt.get("clusters")).isEmpty();
        Map<String, Object> zero = searchOk(Map.of(
                "q", "周报", "context_id", s1, "min_score", "0.5", "clusters", "0"));
        assertThat((List<?>) zero.get("clusters")).isEmpty();
        indexing.processBatch(100); // 收尾排空
    }

    @Test
    void defaultWindowIsServerConfiguredAuto() {
        String p = ctx("/root", "project");
        String s1 = ctx(p, "session");
        String s2 = ctx(p, "session");
        bulk(s1, List.of(
                row("user", "自动扩张锚行甲", 1000L, null),
                row("assistant", "自动扩张锚行乙", 2000L, null)));
        bulk(s2, List.of(row("user", "自动扩张跨会话行", 1500L, null)));

        // 不传 scope（产品客户端的常态）→ 服务端配置窗（缺省 auto）：session 锚按
        // 锚 layer 扩张到挂靠 project 子树——与 descendants（project 起点）同视野
        Map<String, Object> fromSession = recentOk(Map.of("context_id", s1));
        assertThat(hitTexts(fromSession)).containsExactly(
                "自动扩张锚行甲", "自动扩张跨会话行", "自动扩张锚行乙");

        // project 锚不传 scope：非 session 层 → 自身子树（同形）
        Map<String, Object> fromProject = recentOk(Map.of("context_id", p));
        assertThat(hitTexts(fromProject)).containsExactly(
                "自动扩张锚行甲", "自动扩张跨会话行", "自动扩张锚行乙");

        // search 同源共享 resolveScope：session 锚不传 scope 检索跨会话命中
        Map<String, Object> search = searchOk(new LinkedHashMap<>(Map.of(
                "q", "跨会话", "context_id", s1, "min_score", "0.5")));
        assertThat(hitTexts(search)).containsExactly("自动扩张跨会话行");

        // 审计锚 = 调用方报的锚（session），不是服务端扩张后的 project（此处最新一次
        // verbatim-read = 上面 fromSession 的不传 scope 调用）
        assertThat(db.queryForObject(
                "SELECT hits FROM audit_log WHERE event = 'verbatim-read' AND context_id = ? ORDER BY id DESC LIMIT 1",
                Integer.class, s1)).isEqualTo(3);

        // 显式 self 未锁时仍生效（bench 选面能力）：窗缩回本会话
        Map<String, Object> own = recentOk(Map.of("context_id", s1, "scope", "self"));
        assertThat(hitTexts(own)).containsExactly("自动扩张锚行甲", "自动扩张锚行乙");
        indexing.processBatch(100); // 收尾排空
    }

    @Test
    void ttlSweepAnchorsCreatedAtNotTs() {
        String s = ctx("/root", "session");
        long now = System.currentTimeMillis();
        List<String> ids = bulk(s, List.of(
                row("user", "回放旧时刻语料行甲", now - 100 * DAY, null),
                row("user", "回放旧时刻语料行乙", now - 90 * DAY, null)));

        indexing.processBatch(100); // stub 向量化 → verbatim_vec 行落库
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_vec WHERE vb_id IN (?, ?)", Integer.class,
                ids.get(0), ids.get(1))).isEqualTo(2);

        // 锚 created_at：ts 带回放旧时刻、created_at 是刚写入 → 不算过期（锚 ts 会写入即删）
        assertThat(verbatimSvc.sweepExpired()).isZero();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_verbatim WHERE vb_id IN (?, ?)", Integer.class,
                ids.get(0), ids.get(1))).isEqualTo(2);

        // 回拨 created_at 越过 30 天缺省阈值 → 行硬删、outbox 清、vec 级联
        db.update("UPDATE memories_verbatim SET created_at = ? WHERE vb_id IN (?, ?)",
                now - 40 * DAY, ids.get(0), ids.get(1));
        assertThat(verbatimSvc.sweepExpired()).isEqualTo(2);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_verbatim WHERE vb_id IN (?, ?)", Integer.class,
                ids.get(0), ids.get(1))).isZero();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_outbox WHERE vb_id IN (?, ?)", Integer.class,
                ids.get(0), ids.get(1))).isZero();
        assertThat(db.queryForObject(
                "SELECT count(*) FROM verbatim_vec WHERE vb_id IN (?, ?)", Integer.class,
                ids.get(0), ids.get(1))).isZero();

        // 幂等：再扫无行可删
        assertThat(verbatimSvc.sweepExpired()).isZero();
    }

    @Test
    void rejectsBadSearchParameters() {
        String s = ctx("/root", "session");
        bulk(s, List.of(row("user", "参数校验探针行", null, null)));

        // 缺 q / 坏 scope / 越界数值：400（recent 的 limit 同口径）
        assertThat(get("/verbatim/search", Map.of("context_id", s)).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/search", Map.of("q", "探针", "context_id", s, "scope", "up")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/search", Map.of("q", "探针", "context_id", s, "topk", "0")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/search", Map.of("q", "探针", "context_id", s, "topk", "33")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/search", Map.of("q", "探针", "context_id", s, "min_score", "-1")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/search", Map.of("q", "探针", "context_id", s, "clusters", "9")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/search", Map.of("q", "探针", "context_id", "/vb-rg-nope")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/search", Map.of("q", "探针", "context_id", "/vb-rg-nope", "scope", "descendants")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/recent", Map.of("context_id", s, "limit", "0")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/recent", Map.of("context_id", s, "limit", "201")).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/verbatim/recent", Map.of("context_id", "/vb-rg-nope")).getStatusCode().value()).isEqualTo(400);
        // auto 锚未知同口径 400（扩张前的存在性校验）
        assertThat(get("/verbatim/recent", Map.of("context_id", "/vb-rg-nope", "scope", "auto")).getStatusCode().value()).isEqualTo(400);
        indexing.processBatch(100); // 收尾排空
    }
}
