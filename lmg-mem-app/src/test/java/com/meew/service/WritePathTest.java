package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 写路径集成测试：recording 插入 / value 语言无关（无语法门）/ 按名 upsert
 * （乐观锁可选：缺省 last-write-wins、显式传才校验）。
 * 类内各用例用独立 name（w- 前缀），类间共享同一个测试库实例。
 */
public class WritePathTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> meta(Map<String, Object> resp) {
        return (Map<String, Object>) resp.get("meta");
    }

    @Test
    void anonymousIsInsert() {
        Map<String, Object> resp = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root",
                        "kind", "is",
                        "doc", "user prefers Chinese replies")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(resp.get("mem_id")).asString().isNotBlank();
        assertThat(meta(resp).get("version")).isEqualTo(1);
        assertThat(meta(resp)).doesNotContainKey("sig");

        // emb_status 待向量化 + outbox index 事件同事务落一行
        assertThat(db.queryForObject(
                "SELECT emb_status FROM memories WHERE mem_id = ?", String.class, resp.get("mem_id")))
                .isEqualTo("pending");
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'index' AND status = 'pending'",
                Integer.class, resp.get("mem_id")))
                .isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void defnValueLanguageAgnosticAndSigPlainPassthrough() {
        // 非 define 头的 defn value 照常写入（外部宿主可存任意语言技能体）；
        // meta.sig 是普通字段：客户端传了直通存储，服务端不派生不剥离
        Map<String, Object> resp = rest.postForObject("/memories/skill-save", Map.of(
                "context_id", "/root", "kind", "defn", "name", "w-langfree",
                "doc", "d", "value", "def get(a, b):\n    return a",
                "meta", Map.of("trust", 0.9, "sig", "get(a, b)", "version", 42)), Map.class);
        String id = (String) resp.get("mem_id");

        assertThat(meta(resp).get("version")).isEqualTo(1);
        assertThat(db.queryForObject(
                "SELECT meta->>'sig' FROM memories WHERE mem_id = ?", String.class, id))
                .isEqualTo("get(a, b)"); // 普通直通（无服务端派生）
        assertThat(db.queryForObject(
                "SELECT meta->'version' FROM memories WHERE mem_id = ?", String.class, id))
                .isNull(); // version 剥离进物理列，不落 meta
        assertThat(db.queryForObject(
                "SELECT meta->>'trust' FROM memories WHERE mem_id = ?", String.class, id))
                .isEqualTo("0.9"); // 自定义 meta 字段原样透传
    }

    @Test
    void upsertBumpsVersionAndRequeues() {
        Map<String, Object> v1 = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "defn", "name", "w-upsert",
                        "doc", "d1", "value", "(define (f a) a)")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        String id = (String) v1.get("mem_id");
        assertThat(meta(v1).get("version")).isEqualTo(1);

        Map<String, Object> v2 = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "defn", "name", "w-upsert",
                        "doc", "d2", "value", "(define (f a b) b)",
                        "meta", Map.of("version", 1))),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(v2.get("mem_id")).isEqualTo(id); // 同 context 同名 = 同一记忆
        assertThat(meta(v2).get("version")).isEqualTo(2);

        assertThat(db.queryForObject("SELECT version FROM memories WHERE mem_id = ?", Integer.class, id))
                .isEqualTo(2);
        assertThat(db.queryForObject("SELECT value FROM memories WHERE mem_id = ?", String.class, id))
                .contains("(f a b)");
        assertThat(db.queryForObject("SELECT emb_status FROM memories WHERE mem_id = ?", String.class, id))
                .isEqualTo("pending"); // 覆盖后重新排队向量化
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'index'",
                Integer.class, id))
                .isEqualTo(2);
    }

    @Test
    void upsertWithoutValueKeepsBody() {
        Map<String, Object> v1 = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "defn", "name", "w-keep",
                        "doc", "d1", "value", "(define (g x) x)")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        String id = (String) v1.get("mem_id");

        Map<String, Object> v2 = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "defn", "name", "w-keep",
                        "doc", "d2 only",
                        "meta", Map.of("version", 1))),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(meta(v2).get("version")).isEqualTo(2);
        assertThat(db.queryForObject("SELECT value FROM memories WHERE mem_id = ?", String.class, id))
                .contains("(g x)"); // body 保留
    }

    @Test
    void upsertWithoutDocKeepsOldDoc() {
        // 「缺省即不动」对 doc 同口径：不带 doc 的 upsert 保留旧 doc（曾清成空串）
        rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-keepdoc",
                "doc", "kept original doc text"), Map.class);
        Map<String, Object> v2 = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", "w-keepdoc",
                        "meta", Map.of("version", 1))),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(v2.get("mem_id")).isNotNull();
        assertThat(db.queryForObject(
                "SELECT doc FROM memories WHERE context_id = '/root' AND name = 'w-keepdoc'",
                String.class))
                .isEqualTo("kept original doc text");
    }

    @Test
    void upsertMergesMetaUnsentKeysPreserved() {
        // meta 合并语义：未提交的 key 保留旧值（links / keywords 等治理与检索
        // 字段不再被整体替换抹掉），提交的 key 覆盖
        rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-merge",
                "doc", "meta merge probe", "meta", Map.of(
                        "trust", 0.5, "keywords", List.of("mergeword"), "links", List.of("w-merge-anchor"))),
                Map.class);
        rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-merge",
                "meta", Map.of("version", 1, "trust", 0.9)), Map.class);
        String where = "FROM memories WHERE context_id = '/root' AND name = 'w-merge'";
        assertThat(db.queryForObject("SELECT meta->>'trust' " + where, String.class))
                .isEqualTo("0.9"); // 提交覆盖（->> 取标量，不吃 jsonb 空格格式）
        assertThat(db.queryForObject("SELECT meta->'keywords' " + where, String.class))
                .contains("mergeword"); // 未提交的 keywords 保留
        assertThat(db.queryForObject("SELECT meta->'links' " + where, String.class))
                .contains("w-merge-anchor"); // 未提交的 links 保留（治理依赖边）
    }

    @Test
    void upsertMetaExplicitKeyOverrides() {
        // 显式提交同 key = 有意覆盖（如改写 keywords），不是合并保留
        rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-override",
                "doc", "override probe", "meta", Map.of("keywords", List.of("oldword"))), Map.class);
        rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-override",
                "meta", Map.of("version", 1, "keywords", List.of("freshword"))), Map.class);
        String keywords = db.queryForObject(
                "SELECT meta->'keywords' FROM memories WHERE context_id = '/root' AND name = 'w-override'",
                String.class);
        assertThat(keywords).contains("freshword");
        assertThat(keywords).doesNotContain("oldword");
    }

    @Test
    void upsertVersionOptional() {
        // 不带 version = last-write-wins 盲写：无预检直接覆盖（简单写入方零负担）
        Map<String, Object> v1 = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", "w-vopt",
                        "doc", "d1")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        String id = (String) v1.get("mem_id");
        Map<String, Object> v2 = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", "w-vopt",
                        "doc", "d2")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(v2.get("mem_id")).isEqualTo(id); // 同名同一记忆
        assertThat(meta(v2).get("version")).isEqualTo(2); // 盲写也推进版本
        assertThat(db.queryForObject("SELECT doc FROM memories WHERE mem_id = ?", String.class, id))
                .isEqualTo("d2");

        // 显式传且匹配 = 正常更新（保护路径）
        Map<String, Object> v3 = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", "w-vopt",
                        "doc", "d3", "meta", Map.of("version", 2))),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(meta(v3).get("version")).isEqualTo(3);

        // 显式传且不符 = 409（要防丢失更新的调用方才付出预检成本）
        ResponseEntity<Map<String, Object>> r = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", "w-vopt", "doc", "d4",
                        "meta", Map.of("version", 99))),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) r.getBody().get("error")).contains("meta.version=3");
        assertThat(db.queryForObject("SELECT doc FROM memories WHERE mem_id = ?", String.class, id))
                .isEqualTo("d3"); // 冲突不落盘
    }

    @Test
    void validationErrors() {
        assert400("/memories/doc-save", Map.of("doc", "x"));                                 // 缺 context_id
        assert400("/memories/skill-save", Map.of("context_id", "/root", "kind", "emotion",
                "name", "w-badkind", "doc", "x", "value", "(x)"));                           // 非法 kind
        assert400("/memories/skill-save", Map.of("context_id", "/root", "doc", "x",
                "value", "(define (f x) x)"));                                               // defn 缺 name（缺省 defn）
        assert400("/memories/skill-save", Map.of("context_id", "/root", "name", "w-noname",
                "doc", "x"));                                                                // defn 缺 value
        assert400("/memories/doc-save", Map.of("context_id", "/nope", "doc", "x"));          // 未知 context
    }

    private void assert400(String url, Map<String, Object> body) {
        ResponseEntity<Map<String, Object>> r = rest.exchange(url, HttpMethod.POST, new HttpEntity<>(body),
                new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).isNotNull();
        assertThat((String) r.getBody().get("error")).isNotBlank();
    }

    @Test
    void sameNameRebuildAfterDestroy() {
        // 让名重建：destroyed 是终态 tombstone——名字立即让出，同名新建走 INSERT 新 id
        Map<String, Object> first = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "defn", "name", "w-rebuild",
                        "doc", "old doc", "value", "(define (old x) x)")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        String oldId = (String) first.get("mem_id");
        rest.postForObject("/memories/destroy", Map.of("mem_id", oldId), Map.class);

        // 旧语义是 409（destroyed 行挡名）；现在直接新建成功、拿到新 id
        Map<String, Object> second = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "defn", "name", "w-rebuild",
                        "doc", "new doc", "value", "(define (new x) x)")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        String newId = (String) second.get("mem_id");
        assertThat(newId).isNotEqualTo(oldId);
        assertThat(meta(second).get("version")).isEqualTo(1); // 全新生命周期，非 upsert

        // tombstone 保留可审计：按旧 id 仍读到 destroyed；按名操作取活着的那个
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, oldId).get("status"))
                .isEqualTo("destroyed");
        assertThat(rest.getForObject("/memories/get?context_id=/root&name=w-rebuild&facet=doc", Map.class)
                .get("mem_id")).isEqualTo(newId);
        assertThat(rest.getForObject("/memories/get?context_id=/root&name=w-rebuild&facet=doc", Map.class)
                .get("status")).isEqualTo("active");
    }

    @Test
    void crossKindNameReuseRejected() {
        // 名字在 context 内跨 kind 唯一：upsert 从不改 kind，跨 kind 同名落条 = 静默语义破坏
        // （is 捕获条目顶着任务名收 schedule 键，任务面 value 读不回），四方向显式 400。
        // 守卫前置于 version CAS——跨 kind 冲突不是并发冲突，不该以 409 重试语义呈现。
        rest.postForObject("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-cross",
                "doc", "captured is entry"), Map.class);
        rest.postForObject("/memories/skill-save", Map.of(
                "context_id", "/root", "kind", "funcall", "name", "w-crossf",
                "doc", "d", "value", "(funcall greet)"), Map.class);
        rest.postForObject("/memories/skill-save", Map.of(
                "context_id", "/root", "kind", "defn", "name", "w-crossd",
                "doc", "d", "value", "(define (f x) x)"), Map.class);

        assertCrossKind400("/memories/skill-save", Map.of(
                "context_id", "/root", "kind", "funcall", "name", "w-cross",
                "doc", "d", "value", "(funcall greet)"), "kind=is");
        assertCrossKind400("/memories/skill-save", Map.of(
                "context_id", "/root", "kind", "defn", "name", "w-cross",
                "doc", "d", "value", "(define (g x) x)"), "kind=is");
        assertCrossKind400("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-crossf",
                "doc", "d", "meta", Map.of("version", 1)), "kind=funcall");
        assertCrossKind400("/memories/doc-save", Map.of(
                "context_id", "/root", "kind", "is", "name", "w-crossd",
                "doc", "d"), "kind=defn");

        // 同 kind upsert 不受守卫影响：is→is 正常推进，且原 is 行从未被他 kind 提交碰过
        Map<String, Object> v2 = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", "w-cross",
                        "doc", "still is", "meta", Map.of("version", 1))),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(meta(v2).get("version")).isEqualTo(2);
        assertThat(db.queryForObject(
                "SELECT kind FROM memories WHERE context_id = '/root' AND name = 'w-cross'",
                String.class)).isEqualTo("is");
    }

    private void assertCrossKind400(String url, Map<String, Object> body, String expectFragment) {
        ResponseEntity<Map<String, Object>> r = rest.exchange(url, HttpMethod.POST,
                new HttpEntity<>(body), new ParameterizedTypeReference<Map<String, Object>>() {});
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody()).isNotNull();
        assertThat((String) r.getBody().get("error")).contains(expectFragment);
    }

    @Test
    void tombstoneFreesNameAcrossKinds() {
        // destroyed 是终态 tombstone 不占名：is 条目销毁后，同名 funcall 全新建行合法
        // （findActiveByName 只看活行——守卫不挡「让名重建换 kind」）
        Map<String, Object> first = rest.exchange("/memories/doc-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "is", "name", "w-freed",
                        "doc", "old is entry")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        rest.postForObject("/memories/destroy", Map.of("mem_id", first.get("mem_id")), Map.class);

        Map<String, Object> second = rest.exchange("/memories/skill-save", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "context_id", "/root", "kind", "funcall", "name", "w-freed",
                        "doc", "task now", "value", "(funcall greet)")),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(meta(second).get("version")).isEqualTo(1); // 全新生命周期，非 upsert
        assertThat(db.queryForObject(
                "SELECT kind FROM memories WHERE context_id = '/root' AND name = 'w-freed' AND status = 'active'",
                String.class)).isEqualTo("funcall");
    }
}
