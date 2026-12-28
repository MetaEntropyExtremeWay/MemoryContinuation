package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * search 同源附带块（服务端化·**现拼形态**）集成测试：命中条目 meta.domain → 沿链
 * 按域名全等直查成员行 → 读时现拼域全景（聚合无独立清单条目，域清单写形已退役）。
 * 行为锚点：形状与命中序去重 / 已在命中列表的成员不重附（按 mem_id）/ 排除已替代
 * 与域清单遗留行 / 配额参数（截断与 0=关）/ 附带不触发命中强化（直查语义）/
 * load-context 不带块 / GET /memories/domains 域名全集（评估提示词消费面）/
 * 域清单遗留行不进检索与预注入（退役退场谓词）/ 域清单条目 GC 豁免（既定规则：
 * 只衰减不物理销毁）。
 * 共享库注意同 SearchTest：断言只针对自己的行。
 */
public class SearchDomainAttachTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;
    @Autowired
    LifecycleService lifecycle;

    private void ctx(String id, String parent, String layer) {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                id, parent, layer, id);
    }

    @SuppressWarnings("unchecked")
    private String rec(String ctxId, String name, String doc, Map<String, Object> meta) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("context_id", ctxId);
        body.put("kind", "is");
        body.put("name", name);
        body.put("doc", doc);
        if (meta != null) {
            body.put("meta", meta);
        }
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/doc-save", body, Map.class);
        return (String) resp.get("mem_id");
    }

    private String rec(String ctxId, String name, String doc) {
        return rec(ctxId, name, doc, null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> searchRaw(String q, String ctxId, Integer domains) {
        String url = "/memories/search?q={q}&context_id={c}" + (domains == null ? "" : "&domains={d}");
        Object[] args = domains == null
                ? new Object[] { q, ctxId }
                : new Object[] { q, ctxId, domains };
        return (Map<String, Object>) rest.getForObject(url, Map.class, args);
    }

    private double activation(String memId) {
        String meta = db.queryForObject("SELECT meta::text FROM memories WHERE mem_id = ?", String.class, memId);
        int i = meta.indexOf("\"activation\":");
        if (i < 0) {
            return 0.6; // 物理键缺省不存在——读侧 COALESCE 虚拟缺省（未被 reinforce/decay 触碰）
        }
        int end = meta.indexOf(',', i + 13);
        if (end < 0) {
            end = meta.indexOf('}', i + 13);
        }
        return Double.parseDouble(meta.substring(i + 13, end));
    }

    /** 标准场景：源条目带 domain 命中 → 附域全景行（读时现拼成员，行 = 「名：doc 首句」）；
     *  命中成员自身不重附（已在命中列表）。场景纪律：成员 doc 与 query 零词面交叠
     *  （否则成员进 hits 改变形状，bigram 交叠须 <2——CJK trgm 盲、向量 stub 异文本正交）。 */
    @Test
    @SuppressWarnings("unchecked")
    void attachesDomainPanoramaOnHit() {
        String p = "/s7-da-p", s = "/s7-da-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        rec(s, "s7-da-src", "潮汐规律观测记录", Map.of("domain", "远洋水文"));
        rec(p, "s7-da-other", "盐度采样流程及其注意要点", Map.of("domain", "远洋水文"));

        Map<String, Object> resp = searchRaw("潮汐规律观测记录", s, null);
        // 链路中间锚点：源条目确实命中且 meta.domain 在命中行上（附带的输入前提）
        List<Map<String, Object>> results = (List<Map<String, Object>>) resp.get("results");
        assertThat(results.stream().anyMatch(r -> "s7-da-src".equals(r.get("name"))
                && "远洋水文".equals(((Map<?, ?>) r.get("meta")).get("domain")))).isTrue();
        List<Map<String, Object>> domains = (List<Map<String, Object>>) resp.get("domains");
        assertThat(domains).hasSize(1);
        assertThat(domains.get(0).get("domain")).isEqualTo("远洋水文");
        // 现拼行 = 「名：doc 首句」；命中成员（s7-da-src）自身不重附
        assertThat((List<String>) domains.get(0).get("items"))
                .containsExactly("s7-da-other：盐度采样流程及其注意要点");
    }

    /** 同域多条命中只附一块（命中序去重）；域内成员全在命中列表 → 不附（无剩余成员）。 */
    @Test
    @SuppressWarnings("unchecked")
    void dedupesByDomainAndSkipsAllMembersInHits() {
        String p = "/s7-dd-p", s = "/s7-dd-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        rec(s, "s7-dd-a", "珊瑚礁分布调查一", Map.of("domain", "环礁勘察"));
        rec(s, "s7-dd-b", "珊瑚礁分布调查二", Map.of("domain", "环礁勘察"));
        rec(s, "s7-dd-c", "静默测线记录丙", Map.of("domain", "环礁勘察"));
        rec(s, "s7-dd-d", "环礁地质剖面调查丁", Map.of("domain", "环礁地质"));
        rec(s, "s7-dd-e", "环礁地质剖面调查戊", Map.of("domain", "环礁地质"));

        // 域一：两名命中 + 一名未命中（doc 与 query 零交叠）→ 一块，只附未命中成员
        Map<String, Object> resp = searchRaw("珊瑚礁分布调查", s, null);
        List<Map<String, Object>> domains = (List<Map<String, Object>>) resp.get("domains");
        assertThat(domains).hasSize(1);
        assertThat(domains.get(0).get("domain")).isEqualTo("环礁勘察");
        assertThat((List<String>) domains.get(0).get("items")).containsExactly("s7-dd-c：静默测线记录丙");

        // 域二：两名成员全被同一 query 命中 → 无剩余成员，不附（提高配额也不附）
        Map<String, Object> resp2 = searchRaw("环礁地质剖面调查", s, 3);
        assertThat((List<?>) resp2.get("domains")).isEmpty();
    }

    /** 排除面：已替代行（superseded_by 软链——值对账判替代的旧值不进全景）与
     *  域清单遗留行（cognitive=domain-summary）不当成员呈现；配额参数截断与 0=关。 */
    @Test
    @SuppressWarnings("unchecked")
    void excludesSupersededAndLegacyAndHonorsQuota() {
        String p = "/s7-q-p", s = "/s7-q-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        rec(s, "s7-q-a", "季风航线记录一", Map.of("domain", "信风带档案")); // 命中序首域
        rec(s, "s7-q-old", "旧版季风结论归档行", Map.of("domain", "信风带档案", "superseded_by", "s7-q-new"));
        rec(s, "s7-q-new", "新版季风结论更新行", Map.of("domain", "信风带档案"));
        rec(s, "s7-q-leg", "遗留清单冒充成员行", Map.of("domain", "信风带档案", "cognitive", "domain-summary"));
        // 次域行弱命中：与 query 共享恰 2 bigram（季风/记录，fsim 2/5）——配额断言需要它
        // 进 hits，但须严格低于首域行 5/5 的词面分（并列会落 mem_id UUID 决胜，首域不定）
        rec(s, "s7-q-b", "季风记录货轮班期表", Map.of("domain", "远洋货轮"));
        rec(s, "s7-q-bm", "远洋货轮静默成员", Map.of("domain", "远洋货轮"));

        Map<String, Object> resp = searchRaw("季风航线记录", s, 1);
        List<Map<String, Object>> domains = (List<Map<String, Object>>) resp.get("domains");
        // 命中序首域 = 信风带档案（s7-q-a 词面 5/5 全命中 > 次域 2/5，首域确定）
        assertThat(domains).hasSize(1);
        assertThat(domains.get(0).get("domain")).isEqualTo("信风带档案");
        // 只剩新版成员：已替代行与遗留清单行都不进全景
        assertThat((List<String>) domains.get(0).get("items")).containsExactly("s7-q-new：新版季风结论更新行");

        Map<String, Object> two = searchRaw("季风航线记录", s, 2);
        assertThat((List<Map<String, Object>>) two.get("domains"))
                .extracting(d -> d.get("domain"))
                .containsExactly("信风带档案", "远洋货轮"); // 配额放开后两域全在（命中序）

        Map<String, Object> off = searchRaw("季风航线记录", s, 0);
        assertThat((List<?>) off.get("domains")).isEmpty();

        // 越界配额拒收（0 = 关是合法值；负数 / 超 DOMAINS_QUOTA_MAX → 400）
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}&domains={d}", Map.class,
                "x", s, -1).getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}&domains={d}", Map.class,
                "x", s, 9).getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
    }

    /** 不强化不变量：附带呈现 ≠ 命中——全景成员不在 hits（词面隔离），reinforce 不触达
     *  （activation 保持缺省 0.6；源条目命中强化与本断言无关）。 */
    @Test
    void attachDoesNotReinforceMember() {
        String p = "/s7-nr-p", s = "/s7-nr-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        rec(s, "s7-nr-src", "信鸽归巢路径追踪", Map.of("domain", "候鸟迁徙"));
        String member = rec(p, "s7-nr-m1", "环志编号登记规程", Map.of("domain", "候鸟迁徙"));

        searchRaw("信鸽归巢路径追踪", s, null);
        assertThat(activation(member)).isEqualTo(0.6);
    }

    /** load-context 无 query 语义，不附块（domains 字段缺省省略）；域清单遗留行
     *  亦不进预注入（退役退场谓词与检索三路同源）。 */
    @Test
    @SuppressWarnings("unchecked")
    void loadContextHasNoDomainsAndSkipsLegacy() {
        String p = "/s7-lc-p", s = "/s7-lc-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        rec(s, "s7-lc-src", "s7 载入面探针", Map.of("domain", "s7载入域"));
        rec(p, "s7-lc-清单", "s7 载入面遗留清单条目", Map.of("cognitive", "domain-summary"));

        Map<String, Object> resp = (Map<String, Object>) rest.getForObject(
                "/memories/load-context?context_id={c}", Map.class, s);
        assertThat(resp).doesNotContainKey("domains");
        // 两区都不进（is@project 清单行本会落恒注入区——退役退场谓词收在候选层，两区同断）
        for (String zone : new String[] {"results", "ambient"}) {
            assertThat((List<Map<String, Object>>) resp.get(zone))
                    .extracting(r -> r.get("name"))
                    .doesNotContain("s7-lc-清单");
        }
    }

    /** 域清单遗留行不进检索（按名直查也进不来——退役退场谓词收在 appendScope，
     *  三路共此谓词）：清单 doc 即便与 query 全交叠也不出现在 results。 */
    @Test
    @SuppressWarnings("unchecked")
    void legacyChecklistHiddenFromSearch() {
        String p = "/s7-hs-p", s = "/s7-hs-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        rec(p, "s7-hs-checklist", "s7hs 域清单正文内容探针", Map.of("cognitive", "domain-summary"));

        Map<String, Object> resp = searchRaw("s7hs 域清单正文内容探针", s, null);
        assertThat((List<Map<String, Object>>) resp.get("results"))
                .extracting(r -> r.get("name"))
                .doesNotContain("s7-hs-checklist");
    }

    /** GET /memories/domains：沿链全部现有域名字典序；排除已替代成员的域贡献、
     *  排除域清单遗留行；无 domain 行不贡献。 */
    @Test
    @SuppressWarnings("unchecked")
    void listsDomainNames() {
        String p = "/s7-dn-p", s = "/s7-dn-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        rec(s, "s7-dn-a", "深海热泉档案甲", Map.of("domain", "深海热泉"));
        rec(s, "s7-dn-b", "深海热泉档案乙", Map.of("domain", "深海热泉"));
        rec(s, "s7-dn-old", "被替代的旧档案行", Map.of("domain", "已消失域", "superseded_by", "s7-dn-b"));
        rec(s, "s7-dn-leg", "遗留清单行", Map.of("domain", "遗留域", "cognitive", "domain-summary"));
        rec(s, "s7-dn-plain", "无域名普通条目行");

        Map<String, Object> resp = (Map<String, Object>) rest.getForObject(
                "/memories/domains?context_id={c}", Map.class, s);
        assertThat((List<String>) resp.get("domains")).containsExactly("深海热泉");
    }

    /** GC 豁免（既定规则）：跌破 gc 线的域清单不被物理销毁——只衰减不销毁；对照普通行照常 GC。 */
    @Test
    void gcExemptsDomainSummary() {
        String p = "/s7-gc-p", s = "/s7-gc-s";
        ctx(p, "/root", "project");
        ctx(s, p, "session");
        String checklist = rec(p, "s7豁免域", "s7豁免域（域清单 1 项）\n- s7-gc-src：源行",
                Map.of("cognitive", "domain-summary"));
        String plain = rec(p, "s7-gc-plain", "s7 GC 对照普通行");

        db.update("UPDATE memories SET meta = jsonb_set(meta, '{activation}', to_jsonb(0.005::float8)) "
                + "WHERE mem_id IN (?, ?)", checklist, plain);
        lifecycle.sweep();

        String cs = db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, checklist);
        String ps = db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, plain);
        assertThat(cs).isEqualTo("active"); // 清单豁免：只衰减不销毁（存量保档，治理面可达）
        assertThat(ps).isEqualTo("destroyed"); // 普通行照常 GC
    }
}
