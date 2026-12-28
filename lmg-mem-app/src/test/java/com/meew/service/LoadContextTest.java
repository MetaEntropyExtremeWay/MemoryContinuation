package com.meew.service;

import com.meew.config.SearchProperties;
import com.meew.exception.BadRequestException;
import com.meew.repository.ContextRepository;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * load-context 集成测试。无 query 的沿链载入，双区响应：results 资源面
 * （= 注入面「近期活跃」区；defn/funcall + is@session，客户端 topk）+
 * ambient 恒注入区（is@非 session 层，服务端 ambient-topk），按构造不相交。
 * 区宽两层：ambient-topk 服务端缺省、请求可选覆盖（0 = 区关）。
 * 资源面评分 = activation × 新鲜度（乘法）；恒注入区不按热度——所在层离根近的在前、
 * 层内按创建先后。
 * 作用域 / 顺序 / 「谁进前 N」的断言走独立链（parent=null，链上只有本测试的行）：共享库上
 * 挂在 /root 下的链有其他测试遗留的行，而恒注入区 root 层的行全排在 project 行之前——
 * 全量跑时 /root 遗留的 is 行超出区宽上限，挂在 /root 下的 project 行一条也读不到。
 * 层内先后用 createdAt 给定。资源面挂在 /root 下的用例（topk 窗口竞争）一律 bump 抬活。
 */
public class LoadContextTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;
    @Autowired
    ContextRepository contexts;
    @Autowired
    SearchProperties cfg; // topk 上限断言按配置取值（env 可覆盖 topk-max，不写死 99）

    private void ctx(String id, String parent, String layer) {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                id, parent, layer, id);
    }

    @SuppressWarnings("unchecked")
    private String rec(String ctxId, String name, String doc, Map<String, Object> meta) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("context_id", ctxId);
        body.put("kind", "is");
        body.put("name", name);
        body.put("doc", doc);
        if (meta != null) {
            body.put("meta", meta);
        }
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/doc-save", body, Map.class);
        assertThat(resp).as("doc-save 被拒（context=%s name=%s）", ctxId, name).doesNotContainKey("error");
        return (String) resp.get("mem_id");
    }

    private String rec(String ctxId, String name, String doc) {
        return rec(ctxId, name, doc, null);
    }

    /** 项目层 defn 行（资源面夹具）：走 skill-save 写面。 */
    @SuppressWarnings("unchecked")
    private String fn(String ctxId, String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("context_id", ctxId);
        body.put("kind", "defn");
        body.put("name", name);
        body.put("doc", "resource face fixture " + name);
        body.put("value", "(define (" + name + " x)\n  x)");
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/skill-save", body, Map.class);
        return (String) resp.get("mem_id");
    }

    /** 直改物理 activation：API 提交面已收口（透传被剥），测试模拟「生命周期已维护」
     *  状态走 SQL——与 PromotionTest.bump 同模式。 */
    private void bump(String memId, double activation) {
        db.update("UPDATE memories SET meta = meta || '{\"activation\":" + activation + "}'::jsonb WHERE mem_id = ?", memId);
    }

    private Map<String, Object> loadRaw(String ctxId, Integer topk) {
        return loadRaw(ctxId, topk, null);
    }

    /** 区宽全参形态（ambient 请求覆盖面）；null = 该区走服务端缺省（topk 同理）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> loadRaw(String ctxId, Integer topk, Integer ambientTopk) {
        StringBuilder url = new StringBuilder("/memories/load-context?context_id={c}");
        List<Object> vars = new java.util.ArrayList<>();
        vars.add(ctxId);
        if (topk != null) {
            url.append("&topk={k}");
            vars.add(topk);
        }
        if (ambientTopk != null) {
            url.append("&ambient_topk={a}");
            vars.add(ambientTopk);
        }
        return (Map<String, Object>) rest.getForObject(url.toString(), Map.class, vars.toArray());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> results(String ctxId) {
        return (List<Map<String, Object>>) loadRaw(ctxId, null).get("results");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> ambient(String ctxId) {
        return (List<Map<String, Object>>) loadRaw(ctxId, null).get("ambient");
    }

    /** 恒注入区按给定区宽读（缺省区宽装不下的条数时用）。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> ambient(String ctxId, int width) {
        return (List<Map<String, Object>>) loadRaw(ctxId, null, width).get("ambient");
    }

    private static List<String> ids(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> (String) r.get("mem_id")).toList();
    }

    /** 恒注入区按创建先后排：给条目一个明确的创建时间。同一毫秒里连续创建的条目会落到
     *  「创建时间相同、按 mem_id 并列」的分支，顺序断言要确定性就不能靠插入先后。 */
    private void createdAt(String memId, long ts) {
        db.update("UPDATE memories SET created_at = ? WHERE mem_id = ?", ts, memId);
    }

    /** 自建条目的创建时间基准（一小时前，各条目在此基础上按偏移递增）。 */
    private static final long T0 = System.currentTimeMillis() - 3_600_000L;

    // ---------------------------------------------------------------- 作用域与分区

    @Test
    void chainSeesAncestorsNotSiblings() {
        String p = "/s5-iso-p", sa = "/s5-iso-sa", sb = "/s5-iso-sb"; // 独立链：两区只有本测试的行，可做整区断言
        ctx(p, null, "project");
        ctx(sa, p, "session");
        ctx(sb, p, "session");
        String inParent = rec(p, "s5-iso-parent", "load isolation parent probe");
        String inA = rec(sa, "s5-iso-a", "load isolation session a probe");
        String inB = rec(sb, "s5-iso-b", "load isolation session b probe");

        List<Map<String, Object>> res = results(sa);
        List<Map<String, Object>> amb = ambient(sa);
        assertThat(ids(res)).containsExactly(inA).doesNotContain(inB); // 资源面向上可见、不跨兄弟；is@project 不进资源面
        assertThat(ids(amb)).containsExactly(inParent); // 恒注入区收链上稳定层 is、不收 session
        // 行属层透出（meta.layer）：同 search 的 toHit 口径——各行的直属层如实带出
        assertThat(layerOf(res, inA)).isEqualTo("session");
        assertThat(layerOf(amb, inParent)).isEqualTo("project");
    }

    @Test
    void ambientZonePartitionAndExclusions() {
        String p = "/s5-amb", s = "/s5-amb-s"; // 独立链：两区只有本测试的行，可做整区断言
        ctx(p, null, "project");
        ctx(s, p, "session");
        String projIs = rec(p, "s5-amb-is", "ambient zone partition probe");
        String projFn = fn(p, "s5-amb-fn");
        String sessIs = rec(s, "s5-amb-s-is", "ambient zone session probe");
        String depIs = rec(p, "s5-amb-dep", "ambient zone deprecated probe");
        db.update("UPDATE memories SET meta = meta || '{\"deprecated\":true}'::jsonb WHERE mem_id = ?", depIs);
        String supIs = rec(p, "s5-amb-sup", "ambient zone superseded probe");
        db.update("UPDATE memories SET meta = meta || '{\"superseded_by\":\"other\"}'::jsonb WHERE mem_id = ?", supIs);

        List<Map<String, Object>> resRows = results(s);
        List<Map<String, Object>> ambRows = ambient(s);

        // 资源面：is@session + defn（全层）；不含 is@非 session（按构造分流）
        assertThat(ids(resRows)).containsExactlyInAnyOrder(sessIs, projFn);
        // 恒注入区：仅链上 is@非 session；失效/被替代整区排除（非降权）；session 不进
        assertThat(ids(ambRows)).containsExactly(projIs);
        // 行形状白名单同 search（两区同契约）：技能行多一个派生签名 sig，事实行没有
        assertThat(resRows).allSatisfy(r ->
                assertThat(r.keySet()).isSubsetOf("mem_id", "name", "kind", "doc", "meta", "sig"));
        assertThat(resRows).filteredOn(r -> "defn".equals(r.get("kind")))
                .singleElement().satisfies(r -> assertThat(r).containsKey("sig"));
        assertThat(ambRows.get(0)).containsOnlyKeys("mem_id", "name", "kind", "doc", "meta");
    }

    @Test
    void ambientRowsCarryFullDocWhileResultsRowsStayAbbreviated() {
        String p = "/s5-doc", s = "/s5-doc-s"; // 独立链
        ctx(p, null, "project");
        ctx(s, p, "session");
        String longDoc = "甲".repeat(600) + "【中段条款】" + "乙".repeat(600); // 远超 doc 截断上限
        String ambId = rec(p, "s5-doc-amb", longDoc);
        String workId = rec(s, "s5-doc-work", longDoc);

        Map<String, Object> ambRow = ambient(s).get(0);
        assertThat(ambRow).containsEntry("mem_id", ambId)
                .containsEntry("doc", longDoc); // 恒注入区给全文：不截、没有省略标记

        String workDoc = (String) results(s).stream()
                .filter(r -> workId.equals(r.get("mem_id"))).findFirst().orElseThrow().get("doc");
        assertThat(workDoc).hasSize(cfg.docMaxChars()).startsWith("甲").endsWith("乙")
                .doesNotContain("【中段条款】"); // 同一条长文在资源面照旧头尾截断
    }

    @Test
    void destroyedExcluded() {
        String c = "/s5-st";
        ctx(c, "/root", "session");
        // activation 9：共享库上 /root 遗留行（缺省 0.6）不挤掉本断言的探针行（缺省 topk=8）
        String gone = rec(c, "s5-st-gone", "load status probe destroyed doc");
        String live = rec(c, "s5-st-live", "load status probe live doc");
        bump(gone, 9.0);
        bump(live, 9.0);
        rest.postForEntity("/memories/destroy", Map.of("mem_id", gone), Map.class);

        List<String> ids = results(c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).contains(live).doesNotContain(gone);
    }

    // ---------------------------------------------------------------- 评分与排序

    @Test
    void resultsRankActivationTimesFreshness() { // 资源面乘法评分：两信号各自定序（相对位置断言；用 defn 行——is@非 session 已归恒注入区）
        String c = "/s5-rank";
        ctx(c, "/root", "project"); // decay 180 天
        String high = fn(c, "s5-rank-high");
        String low = fn(c, "s5-rank-low");
        String fresh = fn(c, "s5-rank-fresh");
        String stale = fn(c, "s5-rank-stale");
        bump(high, 9.9);
        bump(low, 3.3);
        bump(fresh, 6.6);
        bump(stale, 6.6);
        db.update("UPDATE memories SET updated_at = ? WHERE name = 's5-rank-stale'",
                System.currentTimeMillis() - 60L * 24 * 3600 * 1000); // 回拨 60 天：exp(-60/180) ≈ 0.717 → 4.73

        List<String> ids = results(c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).contains(high, low, fresh, stale);
        assertThat(ids.indexOf(high)).isLessThan(ids.indexOf(low)); // activation 高者前
        assertThat(ids.indexOf(fresh)).isLessThan(ids.indexOf(stale)); // 同 activation 新鲜者前
    }

    @Test
    void ambientOrdersByLayerThenCreationNotHeat() {
        // 独立链（链上只有本测试的行）：链顶 → 中间稳定层 → project → session，三层稳定层各挂条目
        String top = "/s5-ord-top", mid = "/s5-ord-mid", p = "/s5-ord-p", s = "/s5-ord-s";
        ctx(top, null, "org");
        ctx(mid, top, "org");
        ctx(p, mid, "project");
        ctx(s, p, "session");

        String pOld = rec(p, "s5-ord-p-old", "ordering probe project oldest");
        String t1 = rec(top, "s5-ord-t1", "ordering probe top 1");
        String t2 = rec(top, "s5-ord-t2", "ordering probe top 2");
        String m1 = rec(mid, "s5-ord-m1", "ordering probe middle");
        String p2 = rec(p, "s5-ord-p2", "ordering probe project 2");
        String p3 = rec(p, "s5-ord-p3", "ordering probe project 3");
        createdAt(pOld, T0 + 500); // project 层最早的一条：比链顶两条都早
        createdAt(t1, T0 + 1000);
        createdAt(t2, T0 + 1001);
        createdAt(m1, T0 + 2000);
        createdAt(p2, T0 + 3000);
        createdAt(p3, T0 + 3000); // 与 p2 同一创建时间 → 落到按 mem_id 的并列分支
        // 热度与顺序对着干：最早的那条几乎没热度，最后两条热度拉满
        bump(pOld, 0.01);
        bump(p2, 9.5);
        bump(p3, 9.9);

        String firstOfTie = List.of(p2, p3).stream().min(String::compareTo).get();
        List<String> expected = List.of(t1, t2, m1, pOld, firstOfTie, firstOfTie.equals(p2) ? p3 : p2);

        // 层优先于创建时间：project 层最早的 pOld 排在两条比它晚的链顶行之后；层内按创建先后；并列按 mem_id
        assertThat(ids(ambient(s, expected.size()))).containsExactlyElementsOf(expected);
        // 区宽装不下（显式要 5 条）：掉的是排在最后的那条（更深的层里最新的），不是热度最低的 pOld
        assertThat(ids(ambient(s, 5))).containsExactlyElementsOf(expected.subList(0, 5));
        // 缺省区宽：取前 N 条，N 装得下就是全部
        assertThat(ids(ambient(s))).containsExactlyElementsOf(
                expected.subList(0, Math.min(cfg.ambientTopk(), expected.size())));
        // session 层的 is 不进恒注入区
        String sessIs = rec(s, "s5-ord-s-is", "ordering probe session");
        assertThat(ids(ambient(s, expected.size() + 1))).containsExactlyElementsOf(expected).doesNotContain(sessIs);
    }

    @Test
    void chainTopDownPutsSeededRootFirst() {
        // 挂在真 /root 下的链：自根向叶有序——/root 在最前、起点在最后（恒注入区按这个下标分层）
        String p = "/s5-td-p", s = "/s5-td-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        assertThat(contexts.chainTopDown(s)).containsExactly("/root", p, s);
        assertThat(contexts.chainTopDown("/root")).containsExactly("/root");
        assertThatThrownBy(() -> contexts.chainTopDown("/no-such-ctx"))
                .isInstanceOf(BadRequestException.class); // 未知 context 与 chainIds 同口径
    }

    @Test
    void ambientKeepsFirstNInStableOrderAndDropsNewestWhenFull() {
        // 独立链（parent=null，链上只有本测试的行）：「谁进前 N」是整区断言，不能有别的测试的行参与
        String p = "/s5-full", s = "/s5-full-s";
        ctx(p, null, "project");
        ctx(s, p, "session");
        int width = cfg.ambientTopk();
        assumeTrue(width >= 2, "缺省区宽被配置关掉或过小，本用例无从断言");
        String[] ids = new String[width + 2];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = rec(p, "s5-full-" + i, "stable order overflow probe " + i);
            createdAt(ids[i], T0 + i);
        }

        // 缺省区宽：取稳定顺序的前 N 条；多出来的（最新的）不注入——不是「热度高的挤掉热度低的」
        assertThat(ids(ambient(s))).hasSize(width).containsExactlyElementsOf(List.of(ids).subList(0, width));
        // 调大区宽后，刚才没注入的才进来，追加在末尾——前面的顺序不变
        assertThat(ids(ambient(s, width + 2))).containsExactly(ids);
    }

    // ---------------------------------------------------------------- topk 与注入强化

    @Test
    void topkTruncatesAndResponseWhitelist() {
        String c = "/s5-top";
        ctx(c, "/root", "session");
        // bump 9：body 取用强化后跨类 /root 遗留行带物理 activation 0.7 > 缺省 0.6，
        // 不 bump 时 topk 窗口被遗留行占据、白名单断言打到别人家的行（与同类其余用例同款抬活）
        bump(rec(c, "s5-top-a", "topk probe a"), 9.0);
        bump(rec(c, "s5-top-b", "topk probe b"), 9.0);
        bump(rec(c, "s5-top-c", "topk probe c"), 9.0);

        List<Map<String, Object>> hits = (List<Map<String, Object>>) loadRaw(c, 2).get("results");
        assertThat(hits).hasSize(2); // topk 截断（只截资源面）
        assertThat(hits.get(0)).containsOnlyKeys("mem_id", "name", "kind", "doc", "meta"); // 白名单同 search
    }

    @Test
    @SuppressWarnings("unchecked")
    void ambientBudgetIsServerSideNotClientTopk() {
        String p = "/s5-atop", s = "/s5-atop-s"; // 独立链：整区断言不与别的测试的行竞争
        ctx(p, null, "project");
        ctx(s, p, "session");
        int width = cfg.ambientTopk();
        assumeTrue(width >= 1, "缺省区宽被配置关掉，本用例无从断言");
        String[] ids = new String[width + 2];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = rec(p, "s5-atop-" + i, "ambient budget probe " + i);
            createdAt(ids[i], T0 + i);
        }
        String work = rec(s, "s5-atop-s", "ambient budget session probe");

        Map<String, Object> resp = loadRaw(s, 1); // 客户端 topk=1 不放大 ambient 预算
        List<String> amb = ((List<Map<String, Object>>) resp.get("ambient")).stream()
                .map(r -> (String) r.get("mem_id")).toList();
        assertThat(amb).hasSize(width); // 服务端配置预算
        assertThat(amb).containsExactlyElementsOf(List.of(ids).subList(0, width)); // 溢出第 N+1 名起不预注入
        assertThat(((List<Map<String, Object>>) resp.get("results")).stream()
                .map(r -> (String) r.get("mem_id")).toList())
                .as("topk=1 只截资源面").containsExactly(work);
    }

    @Test
    void ambientInjectionReinforcesViaHttp() {
        String p = "/s5-rein", s = "/s5-rein-s"; // 独立链：入窗 / 出窗由创建先后确定，与别的测试的行无关
        ctx(p, null, "project");
        ctx(s, p, "session");
        int width = cfg.ambientTopk();
        assumeTrue(width >= 2, "缺省区宽被配置关掉或过小，本用例无从断言");
        String id = rec(p, "s5-rein-is", "ambient reinforce http probe"); // 入窗首条
        createdAt(id, T0);
        String[] fillers = new String[width - 1]; // 其余入窗行：创建先后排在首条之后
        for (int i = 0; i < fillers.length; i++) {
            fillers[i] = rec(p, "s5-rein-f" + i, "ambient reinforce filler " + i);
            createdAt(fillers[i], T0 + 1 + i);
        }
        String last = fillers[fillers.length - 1]; // 入窗末条
        String noise = rec(p, "s5-rein-noise", "ambient reinforce http noise"); // 第 N+1 条：区宽之外
        createdAt(noise, T0 + width + 1);
        String res = fn(p, "s5-rein-fn");
        // 入选行断言走封顶分支（bump 9.0 / 5.0 +δ → LEAST 钳 1.0）——非封顶 +δ 算术（0.6→0.602、
        // 冷却后 0.604）在 ReinforceTest 服务面钉
        bump(id, 9.0);
        bump(last, 5.0);
        db.update("UPDATE memories SET updated_at = ? WHERE mem_id = ?",
                System.currentTimeMillis() - 5 * 86_400_000L, id); // 给 updated_at 旧值（bump 与否可观察）
        long oldUpdatedAt = db.queryForObject(
                "SELECT updated_at FROM memories WHERE mem_id = ?", Long.class, id);

        loadRaw(s, null);

        assertThat(db.queryForObject("SELECT (meta->>'activation')::float8 FROM memories WHERE mem_id = ?",
                Double.class, id))
                .as("入选行经 HTTP 走注入强化：9.0+δ 被 LEAST 钳到 1.0（接线证明）")
                .isEqualTo(1.0);
        assertThat(db.queryForObject("SELECT (meta->>'activation')::float8 FROM memories WHERE mem_id = ?",
                Double.class, last))
                .as("同批入选行同样被强化（入窗末条 5.0 → 钳 1.0，非只有头名）")
                .isEqualTo(1.0);
        assertThat(db.queryForObject("SELECT meta -> 'last_ambient_ms' IS NOT NULL FROM memories WHERE mem_id = ?",
                Boolean.class, id)).isTrue();
        assertThat(db.queryForObject("SELECT updated_at FROM memories WHERE mem_id = ?", Long.class, id))
                .as("注入不 bump updated_at（被注入非被使用）").isEqualTo(oldUpdatedAt);

        loadRaw(s, null); // 冷却窗内二次注入：幂等
        assertThat(db.queryForObject("SELECT (meta->>'activation')::float8 FROM memories WHERE mem_id = ?",
                Double.class, id)).isEqualTo(1.0);
        assertThat(db.queryForObject("SELECT meta -> 'last_ambient_ms' IS NOT NULL FROM memories WHERE mem_id = ?",
                Boolean.class, noise))
                .as("ambient 预算外行不被注入强化").isFalse();
        assertThat(db.queryForObject("SELECT meta -> 'last_ambient_ms' IS NOT NULL FROM memories WHERE mem_id = ?",
                Boolean.class, res))
                .as("资源面行不进注入强化清单").isFalse();
    }

    // ---------------------------------------------------------------- 区宽覆盖

    @Test
    @SuppressWarnings("unchecked")
    void ambientWidthIsRequestOverridableAndZeroOff() {
        String p = "/s5-wid", s = "/s5-wid-s"; // 独立链：整区断言不与别的测试的行竞争
        ctx(p, null, "project");
        ctx(s, p, "session");
        String[] ambIds = new String[3];
        for (int i = 0; i < ambIds.length; i++) {
            ambIds[i] = rec(p, "s5-wid-amb-" + i, "width override ambient probe " + i);
            createdAt(ambIds[i], T0 + i);
        }
        String work = rec(s, "s5-wid-s", "width override session probe");

        Map<String, Object> resp = loadRaw(s, null, 2); // 请求覆盖区宽（压过服务端缺省）
        List<String> amb = ((List<Map<String, Object>>) resp.get("ambient")).stream()
                .map(r -> (String) r.get("mem_id")).toList();
        assertThat(amb).hasSize(2).containsExactly(ambIds[0], ambIds[1]); // 截断保留头部

        resp = loadRaw(s, null, 0); // 0 = 区关（恒注入区整体不注入）
        assertThat((List<?>) resp.get("ambient")).isEmpty();
        assertThat(((List<Map<String, Object>>) resp.get("results")).stream()
                .map(r -> (String) r.get("mem_id")).toList())
                .as("results 资源面不受区宽 0 影响").containsExactly(work);
    }

    // ---------------------------------------------------------------- 校验

    @Test
    void validatesParameters() {
        assertThat(rest.getForEntity("/memories/load-context", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // 缺 context_id
        assertThat(rest.getForEntity("/memories/load-context?context_id={c}", Map.class, "/no-such-ctx")
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // 未知 context（与 search/recording 同口径）
        assertThat(rest.getForEntity("/memories/load-context?context_id={c}&topk={k}", Map.class, "/root", 0)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/load-context?context_id={c}&topk={k}", Map.class,
                        "/root", cfg.topkMax() + 1)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // ambient_topk：0 = 区关是合法值（与 topk 的 0 非法不同口径），负值 / 超 topk-max 拒
        assertThat(rest.getForEntity("/memories/load-context?context_id={c}&ambient_topk={a}", Map.class,
                        "/root", 0)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity("/memories/load-context?context_id={c}&ambient_topk={a}", Map.class,
                        "/root", -1)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/load-context?context_id={c}&ambient_topk={a}", Map.class,
                        "/root", cfg.topkMax() + 1)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private static String layerOf(List<Map<String, Object>> hits, String memId) {
        return hits.stream().filter(r -> memId.equals(r.get("mem_id"))).findFirst()
                .map(r -> (String) ((Map<?, ?>) r.get("meta")).get("layer")).orElse(null);
    }
}
