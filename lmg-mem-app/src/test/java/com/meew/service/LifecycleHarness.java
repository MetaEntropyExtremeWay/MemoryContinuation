package com.meew.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.support.AbstractPgTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;

/**
 * lifecycle 域测试共用基座：装配字段 + 探针 helper（建链 / 写探针 / 读 meta /
 * 回拨时间）。测试类按机制主题拆分（sweep 衰减+GC / 失败计数 / 强化 / 遗忘治理），
 * worker 经 AbstractPgTest 关闭、sweep 直调。共享库注意：sweep 扫全库——他测试
 * 遗留行 activation 缺省 0.6 且新鲜，远离 gc 阈值不会被误伤；本域探针独立
 * context 前缀隔离。
 */
abstract class LifecycleHarness extends AbstractPgTest {

    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate tx;
    @Autowired LifecycleService lifecycle; // Spring 装配：DefaultLifecyclePolicy + yml 参数

    static final long DAY = 86_400_000L;

    static long now() {
        return System.currentTimeMillis();
    }

    void ctx(String id, String parent, String layer) {
        db.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?,?,?,?,0)",
                id, parent, layer, id);
    }

    /** 晋升缺省目标 /root/main 建链（共享库跨方法 / 跨类幂等）。 */
    void ensureDefaultTarget() {
        db.update("""
                INSERT INTO contexts (context_id, parent_id, layer, label, created_at)
                VALUES ('/root/main', '/root', 'project', 'default main project', 0)
                ON CONFLICT (context_id) DO NOTHING
                """);
    }

    @SuppressWarnings("unchecked")
    String rec(String ctxId, String name, String doc, String value, Map<String, Object> meta) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("context_id", ctxId);
        body.put("kind", value == null ? "is" : "defn");
        body.put("name", name);
        body.put("doc", doc);
        if (value != null) {
            body.put("value", value);
        }
        if (meta != null) {
            body.put("meta", meta);
        }
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject(
                value == null ? "/memories/doc-save" : "/memories/skill-save", body, Map.class);
        return (String) resp.get("mem_id");
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> itemMeta(String memId) {
        return (Map<String, Object>) rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, memId)
                .get("meta");
    }

    void backdate(String memId, long msAgo) {
        db.update("UPDATE memories SET updated_at = ? WHERE mem_id = ?", now() - msAgo, memId);
    }

    /** 直改物理 activation：API 提交面已收口（透传被剥——服务端管理面），测试模拟
     *  「生命周期已维护」状态走 SQL。 */
    void bump(String memId, double activation) {
        db.update("UPDATE memories SET meta = meta || '{\"activation\":" + activation + "}'::jsonb WHERE mem_id = ?", memId);
    }
}
