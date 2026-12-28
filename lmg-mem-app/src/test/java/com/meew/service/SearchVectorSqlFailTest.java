package com.meew.service;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 向量路 SQL 失败降级（缺路可见的另一半）：查询向量化正常、但向量存储
 * SQL 出错时，search 仍 200、全文 / name 路照常召回，且 degraded 带
 * vector-sql 标记——不能把整个检索打成 500，也不能静默当 0 分。
 *
 * 「表失效」用 RENAME 模拟（不是 DROP）：测试库跨类共享（Spring context
 * 缓存、单 JVM 一个 lmg_mem_test），DROP 掉的表不会随后续类的 context
 * 重建（Flyway 见 history 已应用即跳过）——真 DROP 会毒化整轮后续测试。
 * RENAME 同样让一切指名 memories_vec 的 SQL 报 relation does not exist，
 * finally 里改回即完整还原（索引 / FK 随表走，无残留）。
 *
 * 收尾给 session 打「已评估」标：有活跃记忆的 session 会占
 * unevaluated-sessions 的缺省 limit=20，共享库里多出的 session 会把
 * 后续类（PromotionTest）的断言窗口顶穿。
 */
public class SearchVectorSqlFailTest extends AbstractPgTest {

    @Autowired
    JdbcTemplate db;

    @Test
    @SuppressWarnings("unchecked")
    void vectorSqlFailureDegradesVisiblyNot500() {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                "/s4-vq", "/root", "session", "/s4-vq");
        Map<String, Object> rec = (Map<String, Object>) rest.postForObject("/memories/skill-save", Map.of(
                "context_id", "/s4-vq", "kind", "defn", "name", "s4-vq-skill",
                "doc", "vector sql probe distinctive doc text",
                "value", "(define (s4-vq-skill x)\n  x)"), Map.class);
        assertThat(rec.get("mem_id")).isNotNull();

        // 健康基线：三路齐走，degraded 为空
        Map<String, Object> healthy = rest.getForObject(
                "/memories/search?q={q}&context_id={c}", Map.class,
                "vector sql probe distinctive doc text", "/s4-vq");
        assertThat((List<String>) healthy.get("degraded")).isEmpty();

        db.update("ALTER TABLE memories_vec RENAME TO memories_vec_broken"); // 向量路 SQL 必炸
        try {
            Map<String, Object> resp = rest.getForObject(
                    "/memories/search?q={q}&context_id={c}", Map.class,
                    "vector sql probe distinctive doc text", "/s4-vq");
            assertThat((List<String>) resp.get("degraded")).containsExactly("vector-sql");
            List<Map<String, Object>> hits = (List<Map<String, Object>>) resp.get("results");
            assertThat(hits).isNotEmpty(); // 全文路仍召回，不是 500 / 空结果
            assertThat(hits.get(0).get("name")).isEqualTo("s4-vq-skill");
        } finally {
            db.update("ALTER TABLE memories_vec_broken RENAME TO memories_vec");
        }

        // 共享库卫生：打已评估标，退出 unevaluated-sessions 窗口
        rest.postForObject("/lifecycle/session-evaluated", Map.of("context_id", "/s4-vq"), Map.class);
    }
}
