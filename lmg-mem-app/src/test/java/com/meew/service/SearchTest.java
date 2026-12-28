package com.meew.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.config.SearchProperties;
import com.meew.repository.ContextRepository;
import com.meew.repository.SearchRepository;
import com.meew.service.embed.EmbeddingClient;
import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * search 集成测试。stub 向量无语义（同文本 → 同向量、异文本 ≈ 正交），
 * 因此不断言「语义相近排前」——向量路用「q = doc 原文 → 距离 0」构造确定性
 * 断言；词面断言走 pg_trgm（需共享 ≥3 字连续片段，2 字短词靠 keywords 补偿）。
 * 共享库注意：所有 search 的链都汇到 /root，会看到其他测试遗留行——断言只
 * 针对自己的行（在场 / 排第一 / 顺序对），不做穷尽断言。
 */
public class SearchTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;
    @Autowired
    ObjectMapper json;
    @Autowired
    EmbeddingClient embeddings; // 测试上下文 = stub
    @Autowired
    SearchProperties cfg; // topk 上限断言按配置取值（env 可覆盖 topk-max，不写死 99）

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
    private List<Map<String, Object>> search(String q, String ctxId) {
        Map<String, Object> resp = rest.getForObject(
                "/memories/search?q={q}&context_id={c}", Map.class, q, ctxId);
        return (List<Map<String, Object>>) resp.get("results");
    }

    // ---------------------------------------------------------------- 作用域

    @Test
    void chainSeesAncestorsNotSiblings() {
        String p = "/s4-iso-p", sa = "/s4-iso-sa", sb = "/s4-iso-sb";
        ctx(p, "/root", "project");
        ctx(sa, p, "session");
        ctx(sb, p, "session");
        String inParent = rec(p, "s4-iso-parent", "isolation parent probe text");
        String inA = rec(sa, "s4-iso-a", "isolation session a probe text");
        String inB = rec(sb, "s4-iso-b", "isolation session b probe text");

        List<Map<String, Object>> hitsA = search("isolation", sa);
        List<String> ids = hitsA.stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).contains(inParent, inA).doesNotContain(inB); // 向上可见、不跨兄弟
        // 行属层透出（meta.layer）：/memory 渲染 / 客户端按层禁写的面——各行的直属层如实带出
        assertThat(layerOf(hitsA, inParent)).isEqualTo("project");
        assertThat(layerOf(hitsA, inA)).isEqualTo("session");

        List<String> fromB = search("isolation", sb).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(fromB).contains(inB); // 兄弟自己的链内正常可见
    }

    private static String layerOf(List<Map<String, Object>> hits, String memId) {
        return hits.stream().filter(r -> memId.equals(r.get("mem_id"))).findFirst()
                .map(r -> (String) ((Map<?, ?>) r.get("meta")).get("layer")).orElse(null);
    }

    @Test
    void destroyedAndArchivedExcluded() {
        String c = "/s4-st"; // 独立链（root 之上无他路）：状态断言用 q=doc 原文的强匹配做「本应在场」
        ctx(c, "/root", "session");
        String gone = rec(c, "s4-st-gone", "status probe destroyed doc");
        String arch = rec(c, "s4-st-arch", "status probe archived doc");
        rec(c, "s4-st-live", "status probe live doc");

        rest.postForEntity("/memories/destroy", Map.of("mem_id", gone), Map.class);
        db.update("UPDATE memories SET status='archived' WHERE name = 's4-st-arch'");

        List<String> ids = search("status probe", c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).doesNotContain(gone, arch); // 只有 active 出结果
    }

    // ---------------------------------------------------------------- 三路与排序

    @Test
    void nameExactBeatsStrongTextMatch() {
        String c = "/s4-name";
        ctx(c, "/root", "session");
        // 名字精确项的 doc 不含查询词；词面强匹配项的 doc 含查询词但名字不同
        String named = rec(c, "s4-name-target", "sunny skies report content");
        rec(c, "s4-name-decoy", "s4-name-target mentioned inside body text");

        List<Map<String, Object>> hits = search("s4-name-target", c);
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).get("mem_id")).isEqualTo(named); // name 精确直取前排
    }

    @Test
    void nameRouteIsCaseSensitive() { // 大小写变体不做 name 精确：词面项（trgm 不分大小写）夺冠
        String c = "/s4-case";
        ctx(c, "/root", "session");
        String named = rec(c, "s4-case-target", "unrelated content entirely");
        String decoy = rec(c, "s4-case-decoy", "S4-CASE-TARGET inside decoy body");

        List<Map<String, Object>> hits = search("S4-CASE-TARGET", c);
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).get("mem_id")).isEqualTo(decoy);
        assertThat(hits.get(0).get("mem_id")).isNotEqualTo(named);
    }

    @Test
    void exactDocQueryTopsVectorAndText() { // q = doc 原文：词面两路满分（包含率 1 + trgm 高）
        String c = "/s4-fuse";              //（向量路 worker 关闭时无行，不影响排序断言）
        ctx(c, "/root", "session");
        String winner = rec(c, "s4-fuse-w", "unique fusion probe text alpha seven");
        rec(c, "s4-fuse-o", "totally different content kotlin dispatch");

        List<Map<String, Object>> hits = search("unique fusion probe text alpha seven", c);
        assertThat(hits.get(0).get("mem_id")).isEqualTo(winner);
    }

    @Test
    void chineseFulltextMatchesViaContainment() { // trgm 对 CJK 盲（实测零三元组），中文靠词项包含率
        String c = "/s4-zh";
        ctx(c, "/root", "session");
        String sharedRun = rec(c, "s4-zh-run", "查询天气的技能说明"); // doc 含「天气」二字
        String kwId = rec(c, "s4-zh-kw", "alpha beta gamma keywords carrier",
                Map.of("keywords", List.of("天气"))); // doc 不含查询词，keywords 命中
        String noneId = rec(c, "s4-zh-none", "kotlin coroutine dispatch pool");

        List<String> ids = search("天气", c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).contains(sharedRun, kwId);
        // 无词面匹配且无向量行（worker 关）→ 不进候选、不出结果，不陪跑
        assertThat(ids).doesNotContain(noneId);
    }

    @Test
    void expandQueryTermsSplitsCjkBigramsKeepsLatin() { // 纯函数：CJK 词出 bigram、拉丁原样、混合拆段、单字保留
        assertThat(SearchService.expandQueryTerms("摄氏转华氏 函数")).isEqualTo("摄氏 氏转 转华 华氏 函数");
        assertThat(SearchService.expandQueryTerms("celsius fn")).isEqualTo("celsius fn");
        assertThat(SearchService.expandQueryTerms("好")).isEqualTo("好");
        assertThat(SearchService.expandQueryTerms("摄氏celsius")).isEqualTo("摄氏 celsius");
        assertThat(SearchService.expandQueryTerms("  ")).isEqualTo("");
    }

    @Test
    void cjkBigramRecallWhenWordOrderDiffers() { // 整词包含对 CJK 换序盲（「摄氏转华氏」非「摄氏温度转华氏温度」的连续子串）→ bigram 重叠召回
        String c = "/s4-zh-bi";
        ctx(c, "/root", "session");
        String id = rec(c, "s4-zh-bi-w", "摄氏温度转华氏温度的换算说明");

        List<String> ids = search("摄氏转华氏", c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).first().isEqualTo(id); // bigram 3/4 命中（「氏转」无相邻、余全中）→ 词面路前排
    }

    @Test
    void cjkBigramPrecisionHolds() { // 无关中文查询不被 bigram 误召回（precision 不塌）；链独立于 bigram 召回测试
        String c = "/s4-zh-pr";
        ctx(c, "/root", "session");
        String id = rec(c, "s4-zh-bi-2", "摄氏温度转华氏温度的换算补充");

        List<String> ids = search("会议纪要整理", c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).doesNotContain(id);
    }

    @Test
    void nameFragmentMatchesViaFulltextSurface() { // name 并入全文匹配面：按技能名片段找（"celsius" → celsius->fahrenheit；此前 name 路只认完全相等）
        String c = "/s4-name-frag";
        ctx(c, "/root", "session");
        String id = rec(c, "celsius->fahrenheit", "温度换算函数说明 namefrag carrier text");

        List<String> ids = search("celsius", c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).contains(id);
    }

    @Test
    void multiQueryDedupsByBestScore() {
        String c = "/s4-mq";
        ctx(c, "/root", "session");
        String both = rec(c, "s4-mq-both", "dedup probe one and dedup probe two together");
        String one = rec(c, "s4-mq-one", "dedup probe one only line");

        Map<String, Object> resp = rest.exchange(
                "/memories/search?q={a}&q={b}&context_id={c}", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {},
                "dedup probe one", "dedup probe two", c).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hits = (List<Map<String, Object>>) resp.get("results");
        long bothCount = hits.stream().filter(h -> both.equals(h.get("mem_id"))).count();
        assertThat(bothCount).isEqualTo(1); // 跨 query 去重
        assertThat(hits.stream().anyMatch(h -> one.equals(h.get("mem_id")))).isTrue();
    }

    @Test
    void topkTruncatesAndKindFilters() {
        String c = "/s4-k";
        ctx(c, "/root", "session");
        String only = rec(c, "s4-k-only", "truncation target exact doc xyz");

        Map<String, Object> resp = rest.exchange(
                "/memories/search?q={q}&context_id={c}&topk={k}", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {},
                "truncation target exact doc xyz", c, 1).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hits = (List<Map<String, Object>>) resp.get("results");
        assertThat(hits).hasSize(1); // topk=1 且强匹配项必在
        assertThat(hits.get(0).get("mem_id")).isEqualTo(only);

        // 同 doc 写一个 defn：kind 过滤后只出 defn
        rest.postForObject("/memories/skill-save", Map.of(
                "context_id", c, "kind", "defn", "name", "s4-k-fn",
                "doc", "truncation target exact doc xyz",
                "value", "(define (s4-k-fn x)\n  x)"), Map.class);
        Map<String, Object> filtered = rest.exchange(
                "/memories/search?q={q}&context_id={c}&kind={k}&topk={n}", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {},
                "truncation target exact doc xyz", c, "defn", 8).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fhits = (List<Map<String, Object>>) filtered.get("results");
        assertThat(fhits).isNotEmpty();
        assertThat(fhits).allSatisfy(h -> assertThat(h.get("kind")).isEqualTo("defn"));
    }

    // ---------------------------------------------------------------- 白名单与预算

    @Test
    void responseWhitelistAndMetaInjection() {
        String c = "/s4-wl";
        ctx(c, "/root", "session");
        rec(c, "s4-wl-is", "whitelist probe is doc");
        Map<String, Object> fn = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", c, "kind", "defn", "name", "s4-wl-fn",
                        "doc", "whitelist probe defn doc",
                        "value", "(define (s4-wl-fn city)\n  city)")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();

        Map<String, Object> hit = search("whitelist probe defn doc", c).stream()
                .filter(h -> "s4-wl-fn".equals(h.get("name"))).findFirst().orElseThrow(); // defn 具名取（sig 是 defn 专属面）
        assertThat(hit).containsOnlyKeys("mem_id", "name", "kind", "doc", "meta", "evidence", "matched", "sig"); // 白名单（+ 准入面读数 + defn 派生签名）
        assertThat(hit.get("evidence")).isInstanceOf(Number.class); // 读数常态外带
        assertThat(hit.get("matched")).isInstanceOf(Number.class);
        assertThat(hit.get("sig")).isEqualTo("s4-wl-fn(city)"); // defn → 服务端从 value 派生签名（注入面免猜形参）
        Map<String, Object> isHit = search("whitelist probe defn doc", c).stream()
                .filter(h -> "s4-wl-is".equals(h.get("name"))).findFirst().orElseThrow();
        assertThat(isHit).doesNotContainKey("sig"); // is 无签名：NON_NULL 省略，不占白名单位
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) hit.get("meta");
        assertThat(((Number) meta.get("version")).intValue()).isEqualTo(1); // version 注入
        assertThat(fn.get("mem_id")).isNotNull();
    }

    @Test
    void longDocTruncated() {
        String c = "/s4-tr";
        ctx(c, "/root", "session");
        String doc = "truncation long doc " + "x".repeat(600);
        rec(c, "s4-tr-long", doc);
        Map<String, Object> hit = search(doc, c).get(0);
        String out = (String) hit.get("doc");
        // 头尾截断（DocAbbrev）：头 382 + 省略号×2 + 尾 128 = 512——首尾保住，中部截丢
        assertThat(out).startsWith(doc.substring(0, 382));
        assertThat(out).endsWith(doc.substring(doc.length() - 128));
        assertThat(out.length()).isEqualTo(512);
    }

    @Test
    void responseContentTypeDeclaresUtf8() {
        // PS 5.1 等客户端在响应头无 charset 时按 ISO-8859-1 解码中文 → 乱码；显式声明防回归
        org.springframework.http.ResponseEntity<String> re =
                rest.getForEntity("/memories/search?q={q}&context_id={c}", String.class, "x", "/root");
        assertThat(re.getHeaders().getContentType().getCharset())
                .isEqualTo(java.nio.charset.StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- 校验与错误

    @Test
    void validatesParameters() {
        org.springframework.http.ResponseEntity<Map<String, Object>> missingQ = rest.exchange(
                "/memories/search?context_id=/root", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(missingQ.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missingQ.getBody()).containsKey("error");

        org.springframework.http.ResponseEntity<Map<String, Object>> missingCtx = rest.exchange(
                "/memories/search?q=x", HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(missingCtx.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}", Map.class, "", "/root")
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // 空 q
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}&topk={k}", Map.class, "x", "/root", 0)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}&topk={k}", Map.class,
                        "x", "/root", cfg.topkMax() + 1)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}&kind={k}", Map.class, "x", "/root", "bogus")
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}", Map.class, "x", "/no-such-ctx")
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // 未知 context（与 recording 同口径）
    }

    // ---------------------------------------------------------------- 融合权重效应

    @Test
    void priorOnlyRowsDoNotPassMinScore() { // 先验（importance/freshness）不抬门槛——微弱词面交叠（词界填充三元组，sim≈0.016）+ 高 activation 新鲜行，证据分不足 min_score 不入围
        ctx("/s4-pri", "/root", "session");
        String hit = rec("/s4-pri", "s4-pri-hit", "reinforce search probe text");
        String faint = rec("/s4-pri", "s4-r1-fn", "unrelated carrier content"); // 与 query 共享 {"  r"}（词 "r1"↔"reinforce"），psql 实测 sim=0.016
        db.update("UPDATE memories SET meta = meta || '{\"activation\":0.95}'::jsonb WHERE mem_id = ?", faint);

        List<String> ids = search("reinforce search probe text", "/s4-pri").stream()
                .map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).contains(hit);
        assertThat(ids).as("高先验 + 微弱词面交叠：旧口径（门槛卡全分）底分 ≈0.19 过线入围，"
                + "新口径证据分 ≈0.15×0.016 不入围——也就不再被命中强化").doesNotContain(faint);
    }

    @Test
    void partialBigramOverlapAdmittedByMatchedTerms() { // 冷启动回归：doc 与改写 query 真交叠 2 bigram（包含率 0.25 → 证据 0.0375 < min_score），靠词项命中数 ≥2 准入——向量缺位时词面路独扛的复用召回不断档
        String c = "/s4-mt";
        ctx(c, "/root", "session");
        // doc 模拟「评估从原始请求生成」形态：无「列表元素平方函数」连续短语（改写短语是后续轮才造出），
        // 与 query 8 词项交叠恰为 列表/平方 两个
        String id = rec(c, "s4-mt-fn", "对列表中每个数字求平方，返回平方结果列表。参数：数字列表。");

        List<String> ids = search("列表元素平方函数 技能", c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).contains(id);
    }

    @Test
    void singleSharedTermStaysBelowGate() { // 单词项命中（1/4、证据 0.0375）不入围：命中数 <2 且证据分不足——闲聊单点词面重叠不进结果、不被命中强化
        String c = "/s4-mt1";
        ctx(c, "/root", "session");
        String id = rec(c, "s4-mt1-carrier", "整理工具使用说明 single shared carrier"); // 与 query 只共享「整理」

        List<String> ids = search("会议纪要整理归档", c).stream().map(r -> (String) r.get("mem_id")).toList();
        assertThat(ids).doesNotContain(id);
    }

    @Test
    void minScoreOverrideExposesPreGateCandidates() { // 归因探针（min_score=0）：门槛前候选可见，真实门槛由调用方用常态外带的 evidence/matched 本地复算
        String c = "/s4-msov";
        ctx(c, "/root", "session");
        String hit = rec(c, "s4-msov-hit", "准入门槛覆盖探针的强匹配正文记录");
        String carrier = rec(c, "s4-msov-carrier", "归因工具使用说明 diag carrier"); // 与 query 单词项交叠（「归因」）：matched=1、证据分不足——双条件都不过
        String q = "准入门槛覆盖探针归因";

        // 常态（缺省门槛）：强匹配在场且带准入面读数（检索强弱信号），弱交叠被门槛切
        List<Map<String, Object>> def = search(q, c);
        assertThat(def.stream().map(r -> r.get("mem_id"))).contains(hit).doesNotContain(carrier);
        Map<String, Object> hitRow = def.stream()
                .filter(r -> hit.equals(r.get("mem_id"))).findFirst().orElseThrow();
        assertThat((Number) hitRow.get("evidence")).isNotNull(); // 读数常态外带（具体值属配置面，不写死）
        assertThat(hitRow.get("matched")).isInstanceOf(Number.class);

        // 探针（min_score=0）：门槛前候选全可见（弱交叠行也进来，读数复算门槛的素材）
        @SuppressWarnings("unchecked")
        Map<String, Object> probe = rest.getForObject(
                "/memories/search?q={q}&context_id={c}&min_score=0&reinforce=false", Map.class, q, c);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) probe.get("results");
        assertThat(rows.stream().map(r -> r.get("mem_id"))).contains(hit, carrier);
        Map<String, Object> carrierRow = rows.stream()
                .filter(r -> carrier.equals(r.get("mem_id"))).findFirst().orElseThrow();
        assertThat((Number) carrierRow.get("evidence")).isNotNull(); // 证据分外带（具体值属配置面，不写死）
        assertThat(carrierRow.get("matched")).isEqualTo(1); // 与 query 单词项交叠
        assertThat(rows.stream().filter(r -> hit.equals(r.get("mem_id"))).findFirst().orElseThrow()
                .get("evidence")).isNotNull();

        // 越界值拒收（[0,1] 域）
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}&min_score={m}",
                Map.class, "x", c, 1.5).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.getForEntity("/memories/search?q={q}&context_id={c}&min_score={m}",
                Map.class, "x", c, -0.1).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void zeroWeightsFallBackToMetaTiebreak() { // 权重归零 → 语义信号失效 → reviewed/trust 定序
        String c = "/s4-tw";
        ctx(c, "/root", "session");
        String low = rec(c, "s4-tw-low", "tiebreak probe one text", Map.of("trust", 0.1));
        String high = rec(c, "s4-tw-high", "tiebreak probe two text",
                Map.of("trust", 0.99)); // 0.99 避免与其他测试遗留行的 0.9 并列

        SearchProperties zero = new SearchProperties(
                new SearchProperties.Weights(0, 0, 0, 0), 8, 32, 5, 4, 0.0, 2, 512, 0.9, 1.0, null, "",
                Map.of("session", 3, "project", 30, "root", 365, "default", 30));
        SearchService svc = new SearchService(new SearchRepository(db, json), new ContextRepository(db),
                embeddings, zero, new com.meew.repository.MemoryRepository(db),
                new DataSourceTransactionManager(db.getDataSource()));
        List<SearchService.Hit> hits = svc.search(List.of("tiebreak probe"), c, null, 8, null, 0).hits();
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).memId()).isEqualTo(high); // 分全零时 trust 定序
        assertThat(hits.stream().map(SearchService.Hit::memId)).contains(low, high);
    }
}
