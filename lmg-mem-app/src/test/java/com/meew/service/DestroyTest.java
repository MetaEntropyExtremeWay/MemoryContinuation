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
 * destroy 端点：状态翻转 + 向量级联 + outbox delete + 依赖反查。
 */
public class DestroyTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    @SuppressWarnings("unchecked")
    private String rec(String name, Map<String, Object> meta) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of(
                "context_id", "/root", "kind", "is", "name", name, "doc", "doc of " + name));
        if (meta != null) {
            body.put("meta", meta);
        }
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/doc-save", body, Map.class);
        return (String) resp.get("mem_id");
    }

    private ResponseEntity<Map<String, Object>> destroy(Map<String, Object> body) {
        return rest.exchange("/memories/destroy", HttpMethod.POST, new HttpEntity<>(body),
                new ParameterizedTypeReference<Map<String, Object>>() {});
    }

    private void insertVec(String memId) {
        db.update("""
                INSERT INTO memories_vec (mem_id, embedding)
                SELECT ?, ('[' || array_to_string(array_agg(0.1), ',') || ']')::vector
                FROM generate_series(1, 2560)
                """, memId);
    }

    @Test
    void destroyByNameWalksChainToProjectLayer() {
        // project 层条目：从其下的 session 按名销毁 → 服务端沿祖先链命中（客户端只报自己的 context_id）
        rest.postForObject("/contexts", Map.of(
                "context_id", "/root/main", "parent_id", "/root", "layer", "project"), Map.class);
        Map<String, Object> proj = new java.util.HashMap<>(Map.of(
                "context_id", "/root/main", "kind", "is", "name", "d-chain", "doc", "promoted"));
        rest.postForObject("/memories/doc-save", proj, Map.class);

        ResponseEntity<Map<String, Object>> r = destroy(Map.of(
                "context_id", "/root/main/s-1", "name", "d-chain"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("status")).isEqualTo("destroyed");
    }

    @Test
    @SuppressWarnings("unchecked") // Jackson 反序列化 Map 的既定形状，类型系统表达不了
    void destroyByNameSkipsShallowTombstoneToActiveDeeperRow() {
        // 晋升退役形态：session 源行墓碑 + 上层活克隆——按名销毁必须越过墓碑命中活行
        // （停在墓碑幂等假成功会让活克隆永远删不掉）；活行清掉后再 forget 仍幂等成功
        rest.postForObject("/contexts", Map.of(
                "context_id", "/root/main", "parent_id", "/root", "layer", "project"), Map.class);
        rest.postForObject("/contexts", Map.of(
                "context_id", "/root/main/s-tomb", "parent_id", "/root/main", "layer", "session"), Map.class);
        Map<String, Object> proj = new java.util.HashMap<>(Map.of(
                "context_id", "/root/main", "kind", "is", "name", "d-tomb-hop", "doc", "clone"));
        String clone = (String) ((Map<String, Object>) rest.postForObject("/memories/doc-save", proj, Map.class))
                .get("mem_id");
        Map<String, Object> sess = new java.util.HashMap<>(Map.of(
                "context_id", "/root/main/s-tomb", "kind", "is", "name", "d-tomb-hop", "doc", "source"));
        String src = (String) ((Map<String, Object>) rest.postForObject("/memories/doc-save", sess, Map.class))
                .get("mem_id");
        assertThat(destroy(Map.of("mem_id", src)).getStatusCode()).isEqualTo(HttpStatus.OK); // 源行先成墓碑

        // 从 session 按名 forget：hop1 是墓碑、hop2 是活克隆——必须删到活克隆
        ResponseEntity<Map<String, Object>> r = destroy(Map.of(
                "context_id", "/root/main/s-tomb", "name", "d-tomb-hop"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("mem_id")).isEqualTo(clone);
        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, clone))
                .isEqualTo("destroyed");

        // 活行清掉后（链上只剩墓碑）再 forget：幂等成功、命中墓碑 id（二次调用语义不变）
        ResponseEntity<Map<String, Object>> again = destroy(Map.of(
                "context_id", "/root/main/s-tomb", "name", "d-tomb-hop"));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("mem_id")).isEqualTo(src);
        assertThat(again.getBody().get("status")).isEqualTo("destroyed");
    }

    @Test
    void destroyByNameRootActiveIsForbiddenNot404() {
        // root 活行：agent 链按名销毁 → 403 明确拒绝（此前 404「未找到」让用户以为名字不存在）；
        // root 行原样 active。admin 面不走本路径。
        String id = rec("d-root-only", null);

        assertThat(destroy(Map.of("context_id", "/root/main/s-1", "name", "d-root-only")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(destroy(Map.of("context_id", "/root/main", "name", "d-root-only")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, id))
                .isEqualTo("active"); // root 行原样
    }

    @Test
    @SuppressWarnings("unchecked") // Jackson 反序列化 Map 的既定形状，类型系统表达不了
    void destroyByNameRootActiveBeatsChainTombstone() {
        // root 活行 + 浅层墓碑：守卫优先于链上墓碑的幂等回报——不是「已销毁」而是 403，
        // 否则同名 root 行会因浅层墓碑被误报已销毁（活行永远够不着的另一种假成功）
        rest.postForObject("/contexts", Map.of(
                "context_id", "/root/main", "parent_id", "/root", "layer", "project"), Map.class);
        rest.postForObject("/contexts", Map.of(
                "context_id", "/root/main/s-grd", "parent_id", "/root/main", "layer", "session"), Map.class);
        Map<String, Object> sess = new java.util.HashMap<>(Map.of(
                "context_id", "/root/main/s-grd", "kind", "is", "name", "d-grd", "doc", "source"));
        String src = (String) ((Map<String, Object>) rest.postForObject("/memories/doc-save", sess, Map.class))
                .get("mem_id");
        assertThat(destroy(Map.of("mem_id", src)).getStatusCode()).isEqualTo(HttpStatus.OK); // 浅层先成墓碑
        String rootId = rec("d-grd", null); // root 同名活行

        assertThat(destroy(Map.of("context_id", "/root/main/s-grd", "name", "d-grd")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, rootId))
                .isEqualTo("active"); // root 活行未被碰
    }

    @Test
    void destroyByNameRootTombstoneOnlyIsIdempotent() {
        // root 只剩墓碑、链上无行：守卫只拦活行——曾销毁过的名字按幂等口径回 destroyed，不 404
        String id = rec("d-root-dead", null);
        assertThat(destroy(Map.of("mem_id", id)).getStatusCode()).isEqualTo(HttpStatus.OK); // root 行先成墓碑

        ResponseEntity<Map<String, Object>> r = destroy(Map.of(
                "context_id", "/root/main/s-1", "name", "d-root-dead"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("mem_id")).isEqualTo(id);
        assertThat(r.getBody().get("status")).isEqualTo("destroyed");
    }

    @Test
    void destroySoftDeletesVectorAndQueuesDeleteEvent() {
        String id = rec("d-alpha", null);
        insertVec(id);

        ResponseEntity<Map<String, Object>> r = destroy(Map.of("mem_id", id));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("status")).isEqualTo("destroyed");

        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, id))
                .isEqualTo("destroyed"); // 主数据保留（可审计/可撤销），仅状态翻转
        assertThat(db.queryForObject(
                "SELECT count(*) FROM memories_vec WHERE mem_id = ?", Integer.class, id))
                .isZero(); // 派生向量即时删除
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'delete' AND status = 'pending'",
                Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked") // Jackson 反序列化 List<String> 的既定形状，类型系统表达不了
    void destroyBlockedByDependentsThenForce() {
        String parent = rec("d-parent", null);
        String child = rec("d-child", Map.of("links", List.of(parent))); // 正向边：child -> parent

        ResponseEntity<Map<String, Object>> blocked = destroy(Map.of("mem_id", parent));
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) blocked.getBody().get("error")).contains("dependents");
        assertThat((List<String>) blocked.getBody().get("dependents")).containsExactly(child);
        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, parent))
                .isEqualTo("active"); // warn 模式不动主数据

        ResponseEntity<Map<String, Object>> forced = destroy(Map.of("mem_id", parent, "mode", "force"));
        assertThat(forced.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<String>) forced.getBody().get("dependents")).containsExactly(child);
        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, parent))
                .isEqualTo("destroyed");
        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, child))
                .isEqualTo("active"); // 依赖方不被级联（GC 级联是后续阶段，按请求参数）
    }

    @Test
    void destroyIsIdempotent() {
        String id = rec("d-idem", null);
        assertThat(destroy(Map.of("mem_id", id)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(destroy(Map.of("mem_id", id)).getStatusCode()).isEqualTo(HttpStatus.OK); // 重复销毁幂等
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'delete'",
                Integer.class, id))
                .isEqualTo(1); // 只发一次 delete 事件
    }

    @Test
    void destroyByNameAndErrors() {
        rec("d-byname", null); // rec 固定 context_id=/root
        // root 层按名销毁：活行 → 403 明确拒绝（agent 链含 /root 直连；此前 404 让用户以为名字
        // 不存在——重复 forget 无效却报「未找到」的迷惑源）；精确 mem_id 直销毁不受此限
        assertThat(destroy(Map.of("context_id", "/root", "name", "d-byname")).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(destroy(Map.of("mem_id", "nope")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(destroy(Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // 无定位参数
    }

    // ---------- 域清单清账（forget 联动） ----------

    /** 清单条目种子：is + meta.cognitive=domain-summary（生成侧域清单的落盘形态），固定 /root。 */
    @SuppressWarnings("unchecked")
    private String domainList(String name, String doc) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of(
                "context_id", "/root", "kind", "is", "name", name, "doc", doc));
        body.put("meta", Map.of("cognitive", "domain-summary"));
        return (String) ((Map<String, Object>) rest.postForObject("/memories/doc-save", body, Map.class))
                .get("mem_id");
    }

    @Test
    @SuppressWarnings("unchecked") // Jackson 反序列化 Map 的既定形状，类型系统表达不了
    void forgetScrubsDomainListLineAndRecountsHeader() {
        // 名字命中才剥行（sy-in 不误伤 sy-in2——全角冒号定界、名精确到边界）；
        // 头行计数重算；清单存续；doc 变更走 outbox index；清账审计留 domain-scrub 行
        String listId = domainList("memory-skills", "memory-skills（域清单 3 项）\n"
                + "- sy-in：接收数字 x，返回其两倍\n"
                + "- sy-in2：接收数字 x，返回其平方\n"
                + "- sy-out：接收数字 x，返回其一半");
        String member = rec("sy-in", null);

        ResponseEntity<Map<String, Object>> r = destroy(Map.of("mem_id", member));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> scrubs = (List<Map<String, Object>>) r.getBody().get("domain_scrubs");
        assertThat(scrubs).hasSize(1);
        assertThat(scrubs.get(0)).containsEntry("list_name", "memory-skills")
                .containsEntry("action", "line-removed").containsEntry("remaining", 2);

        assertThat(db.queryForObject("SELECT doc FROM memories WHERE mem_id = ?", String.class, listId))
                .isEqualTo("memory-skills（域清单 2 项）\n"
                        + "- sy-in2：接收数字 x，返回其平方\n"
                        + "- sy-out：接收数字 x，返回其一半");
        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, listId))
                .isEqualTo("active"); // 清单存续
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'index' AND status = 'pending'",
                Integer.class, listId)).isEqualTo(2); // doc 变更，检索面跟上（2 = 种子 doc-save 留的一条 + 清账追加的一条；测试环境无 outbox worker 消费）
        assertThat(db.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'domain-scrub' AND mem_id = ? AND hits = 2",
                Integer.class, listId)).isEqualTo(1); // 事务外清账审计，hits=剥后剩余行数
    }

    @Test
    @SuppressWarnings("unchecked") // Jackson 反序列化 Map 的既定形状，类型系统表达不了
    void forgetLastDomainMemberDestroysTheList() {
        // 成员剥空 → 清单条目一并销毁（与 doDestroy 同三步：墓碑 + 向量删 + outbox delete）
        String listId = domainList("math-helpers", "math-helpers（域清单 1 项）\n- only-one：返回 42");
        String member = rec("only-one", null);
        insertVec(listId);

        ResponseEntity<Map<String, Object>> r = destroy(Map.of("mem_id", member));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> scrubs = (List<Map<String, Object>>) r.getBody().get("domain_scrubs");
        assertThat(scrubs).extracting(s -> s.get("action")).containsExactly("list-destroyed");

        assertThat(db.queryForObject("SELECT status FROM memories WHERE mem_id = ?", String.class, listId))
                .isEqualTo("destroyed");
        assertThat(db.queryForObject("SELECT count(*) FROM memories_vec WHERE mem_id = ?",
                Integer.class, listId)).isZero(); // 向量即时删除
        assertThat(db.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE mem_id = ? AND event_type = 'delete' AND status = 'pending'",
                Integer.class, listId)).isEqualTo(1);
    }

    @Test
    void forgetUnlistedOrListItselfScrubsNothing() {
        // 名字不在任何清单行 → 清账空手；销毁清单条目自身 → 不自剥（domain-summary 早退）
        String listId = domainList("skills-x", "skills-x（域清单 1 项）\n- other-name：占位");
        String plain = rec("no-list-entry", null);

        ResponseEntity<Map<String, Object>> r = destroy(Map.of("mem_id", plain));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) r.getBody().get("domain_scrubs")).isEmpty();

        ResponseEntity<Map<String, Object>> lr = destroy(Map.of("mem_id", listId));
        assertThat(lr.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) lr.getBody().get("domain_scrubs")).isEmpty();
    }
}
