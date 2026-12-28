package com.meew.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * memories 表数据访问（读：定位 / 概要 / 治理视图；写：插入 / 乐观锁更新 / 状态翻转）。
 * 行形状近似的查询各自成方法（item / links / destroy / function 的按 id 与按名变体），
 * 返回原始行，记录形状与 meta JSON 解析归调用方服务。
 * 依赖反查（meta.links 全库反查 active 行）是销毁级联拦截与 /memories/links 反向边的
 * 共同口径，单点在此。
 */
@Repository
public class MemoryRepository {

    /** 同名 lookup 结果（只看未销毁行：destroyed 是终态 tombstone，不占名、不可 upsert 复活）。
     *  带 kind：名字在 context 内跨 kind 唯一，调用方需现 kind 判跨 kind 撞名。 */
    public record ActiveName(String memId, int version, String kind) {}

    private final JdbcTemplate jdbc;

    public MemoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 同 context 内按名取未销毁行（recording upsert / 晋升查重定位）；无命中返回 null。 */
    public ActiveName findActiveByName(String contextId, String name) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT mem_id, version, kind FROM memories WHERE context_id = ? AND name = ? AND status <> 'destroyed'",
                contextId, name);
        return rows.isEmpty() ? null : new ActiveName(
                (String) rows.get(0).get("mem_id"), ((Number) rows.get(0).get("version")).intValue(),
                (String) rows.get(0).get("kind"));
    }

    /** 新行插入（version=1 / active / emb pending）；同名并发竞态抛 DuplicateKeyException 由调用方裁决。 */
    public void insert(String memId, String contextId, String kind, String name, String doc,
                       String value, String metaJson, long now) {
        jdbc.update("""
                INSERT INTO memories
                  (mem_id, context_id, kind, name, doc, value, meta, version,
                   status, emb_status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 1, 'active', 'pending', ?, ?)
                """, memId, contextId, kind, name, doc, value, metaJson, now, now);
    }

    /** 旧行一次取全（upsert 保留语义的底：value / doc / meta 原文）。 */
    public Map<String, Object> fetchForUpsert(String memId) {
        return jdbc.queryForMap(
                "SELECT value, doc, meta::text AS meta_json FROM memories WHERE mem_id = ?", memId);
    }

    /**
     * 乐观锁更新（成功则 version+1、emb 重置 pending）；返回受影响行数（0 = 并发写冲突）。
     * expectVersion 为 null 时走盲写变体（last-write-wins：不比对版本直接覆盖）；
     * 显式传版本时 version 匹配才动。
     */
    public int updateVersioned(String memId, String doc, String value, String metaJson,
                               Integer expectVersion, long now) {
        if (expectVersion == null) {
            return jdbc.update("""
                    UPDATE memories
                    SET doc = ?, value = ?, meta = ?::jsonb, version = version + 1,
                        emb_status = 'pending', updated_at = ?
                    WHERE mem_id = ?
                    """, doc, value, metaJson, now, memId);
        }
        return jdbc.update("""
                UPDATE memories
                SET doc = ?, value = ?, meta = ?::jsonb, version = version + 1,
                    emb_status = 'pending', updated_at = ?
                WHERE mem_id = ? AND version = ?
                """, doc, value, metaJson, now, memId, expectVersion);
    }

    /** item 定位（按 id）：七字段白名单 + version + meta 原文 + 行属层（LEFT JOIN——读面
     *  meta.layer 透出，/memory 下钻只读标记的面；行脱离 context 树时 layer 缺省不阻断取回）。 */
    public List<Map<String, Object>> itemRowById(String memId) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.context_id, m.kind, m.name, m.doc, m.status, m.version,
                       m.meta::text AS meta_json, c.layer
                FROM memories m LEFT JOIN contexts c ON c.context_id = m.context_id
                WHERE m.mem_id = ?
                """, memId);
    }

    /** item 定位（按 context+name）：active 限定——同名墓碑（晋升退役 / 销毁残留）不命中，浅层
     *  墓碑也不再遮蔽链上深层活行（沿链继续上溯）。治理要见墓碑走 governanceRowByName（复活通路）。 */
    public List<Map<String, Object>> itemRowByName(String contextId, String name) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.context_id, m.kind, m.name, m.doc, m.status, m.version,
                       m.meta::text AS meta_json, c.layer
                FROM memories m LEFT JOIN contexts c ON c.context_id = m.context_id
                WHERE m.context_id = ? AND m.name = ? AND m.status = 'active'
                ORDER BY m.version DESC LIMIT 1
                """, contextId, name);
    }

    /** 治理定位（destroy 用，按 id）：含 JOIN contexts 的 layer——治理钩子 MemView 要。 */
    public List<Map<String, Object>> governanceRowById(String memId) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.status, m.kind, m.context_id, m.name,
                       m.meta::text AS meta_json, c.layer
                FROM memories m JOIN contexts c ON c.context_id = m.context_id
                WHERE m.mem_id = ?
                """, memId);
    }

    /** 治理定位（按 context+name）：定位口径同 {@link #itemRowByName}（活着的优先）。 */
    public List<Map<String, Object>> governanceRowByName(String contextId, String name) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.status, m.kind, m.context_id, m.name,
                       m.meta::text AS meta_json, c.layer
                FROM memories m JOIN contexts c ON c.context_id = m.context_id
                WHERE m.context_id = ? AND m.name = ?
                ORDER BY (m.status = 'active') DESC, m.version DESC LIMIT 1
                """, contextId, name);
    }

    /** 域成员直查（同源附带读·现拼形态）：沿链按 meta.domain **全等**批量取 active 成员行，
     *  读时现拼域全景——聚合不再有独立清单条目（域清单写形已退役）。排除已替代行
     *  （superseded_by 软链——值对账判替代的旧值不进全景）与域清单遗留行
     *  （cognitive=domain-summary——退役写形的存量数据，不当成员呈现）。
     *  绕过检索准入与命中强化（附带呈现 ≠ 命中）——实现不变量：不得自调 search 管线。
     *  域是集合不是帧（同号即同域成员，无链序遮蔽）；成员序按 mem_id 稳定。 */
    public List<Map<String, Object>> domainMemberRows(List<String> domains, List<String> chain) {
        if (domains.isEmpty() || chain.isEmpty()) {
            return List.of();
        }
        String sql = """
                SELECT mem_id, name, doc, meta->>'domain' AS domain
                FROM memories
                WHERE status = 'active'
                  AND context_id IN (%s)
                  AND meta->>'domain' IN (%s)
                  AND COALESCE(meta->>'superseded_by', '') = ''
                  AND COALESCE(meta->>'cognitive', '') <> 'domain-summary'
                ORDER BY mem_id
                """.formatted(placeholders(chain.size()), placeholders(domains.size()));
        List<Object> params = new ArrayList<>(chain);
        params.addAll(domains);
        return jdbc.queryForList(sql, params.toArray());
    }

    /** 域名全集直查（评估提示词的「现有域名清单」用——同主题沿用既有名，全等语义的
     *  命名收敛面）：沿链取 active、未替代、非域清单遗留行的 distinct 域名，字典序稳定。
     *  直查零检索，与 {@link #domainMemberRows} 同纪律。 */
    public List<String> domainNames(List<String> chain) {
        if (chain.isEmpty()) {
            return List.of();
        }
        String sql = """
                SELECT DISTINCT meta->>'domain' AS domain
                FROM memories
                WHERE status = 'active'
                  AND context_id IN (%s)
                  AND COALESCE(meta->>'domain', '') <> ''
                  AND COALESCE(meta->>'superseded_by', '') = ''
                  AND COALESCE(meta->>'cognitive', '') <> 'domain-summary'
                ORDER BY 1
                """.formatted(placeholders(chain.size()));
        return jdbc.queryForList(sql, String.class, chain.toArray());
    }

    /** 管理面浏览计数（scope 集合 + 可选 kind / status 过滤）。 */
    public long countBy(List<String> scope, String kind, String status) {
        Long total = jdbc.queryForObject("SELECT count(*) FROM memories " + where(scope, kind, status),
                Long.class, args(scope, kind, status).toArray());
        return total == null ? 0 : total;
    }

    /** 管理面浏览行（updated_at DESC, mem_id ASC 分页；与 {@link #itemRowById} 同列）。 */
    public List<Map<String, Object>> listBy(List<String> scope, String kind, String status, int limit, int offset) {
        List<Object> a = args(scope, kind, status);
        a.add(limit);
        a.add(offset);
        return jdbc.queryForList("SELECT mem_id, context_id, kind, name, doc, status, version, meta::text AS meta_json "
                + "FROM memories " + where(scope, kind, status) + " ORDER BY updated_at DESC, mem_id ASC LIMIT ? OFFSET ?",
                a.toArray());
    }

    private static String where(List<String> scope, String kind, String status) {
        return "WHERE context_id IN (" + String.join(",", Collections.nCopies(scope.size(), "?")) + ")"
                + (kind == null ? "" : " AND kind = ?")
                + (status == null ? "" : " AND status = ?");
    }

    private static List<Object> args(List<String> scope, String kind, String status) {
        List<Object> a = new ArrayList<>(scope);
        if (kind != null) {
            a.add(kind);
        }
        if (status != null) {
            a.add(status);
        }
        return a;
    }

    /** links 概要行：id 批 → 六字段白名单（指向已被物理 GC 清掉行的悬挂边自然缺席）。 */
    public List<Map<String, Object>> rowsByIds(List<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        String in = String.join(",", Collections.nCopies(ids.size(), "?"));
        return jdbc.queryForList(
                "SELECT mem_id, context_id, kind, name, doc, status FROM memories WHERE mem_id IN (" + in + ")",
                ids.toArray());
    }

    /** 依赖反查：active 行里 meta.links 含本 id 的记忆（销毁级联拦截与 /memories/links 反向边同口径）。 */
    public List<String> dependentIds(String memId) {
        return jdbc.queryForList("""
                SELECT mem_id FROM memories
                WHERE status = 'active'
                  AND jsonb_exists(COALESCE(meta->'links', '[]'::jsonb), ?)
                """, String.class, memId);
    }

    /** 依赖边登记（任务面写边）：落在**依赖方自身** meta.links——与全库「links = 我依赖谁」
     *  同构（衰减豁免 / destroy 反查 / /memories/links 反向边都走 {@link #dependentIds}
     *  全库反查，单一口径）。任务引用恰一个技能：整组覆盖为单元素数组（换绑即重写）。
     *  jsonb_set 直改不 bump version / emb_status：机械触碰非内容更新（同强化 / 失败标记
     *  口径），乐观锁与重索引不受扰。 */
    public void setDependencyLinks(String memId, String targetMemId) {
        jdbc.update("""
                UPDATE memories SET meta = jsonb_set(meta, '{links}', to_jsonb(ARRAY[?::text]))
                WHERE mem_id = ?
                """, targetMemId, memId);
    }

    /** 依赖边摘除（任务改意图态时）：直接删 links 键——无引用的任务不带空数组残留。 */
    public void removeDependencyLinks(String memId) {
        jdbc.update("UPDATE memories SET meta = meta - 'links' WHERE mem_id = ? AND jsonb_exists(meta, 'links')",
                memId);
    }

    /** 调度核运行时补丁定位：mem_id + 乐观版本双条件 + FOR UPDATE 行锁（空 = 版本已移动，
     *  409 由服务层判）。行锁在调用方事务内持有到整块重写完成——与 skill-save 写面互斥。 */
    public List<Map<String, Object>> lockRowForRuntime(String memId, int expectVersion) {
        return jdbc.queryForList("""
                SELECT mem_id, meta::text AS meta_json FROM memories
                WHERE mem_id = ? AND version = ? FOR UPDATE
                """, memId, expectVersion);
    }

    /** 运行时键整块重写（锁内、组合已由服务层完成）：机械触碰——不动 doc / value / emb_status
     *  （同 setDependencyLinks 口径），version+1 供 CAS 链、updated_at 前移（最后使用语义）。 */
    public void writeMetaLocked(String memId, String metaJson, long now) {
        jdbc.update("UPDATE memories SET meta = ?::jsonb, version = version + 1, updated_at = ? WHERE mem_id = ?",
                metaJson, now, memId);
    }

    /** 任务清单行（/scheds：带 schedule 键的 active 条目）。
     *  status / type 过滤的是 meta 里的任务生命周期键（armed/…）与 schedule.type，
     *  不是物理 status 列；name 词面 ILIKE 包含；contextId = 归属 subtree 过滤
     *  （该 context 及其任意深度子层——宿主只拉本 project 子树，见控制器 javadoc）。 */
    public List<Map<String, Object>> schedRows(String status, String nameLike, String type,
                                               String contextId, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT mem_id, context_id, kind, name, doc, value, version, meta::text AS meta_json
                FROM memories
                WHERE status = 'active' AND jsonb_exists(meta, 'schedule')""");
        List<Object> params = new ArrayList<>();
        appendSchedFilters(sql, params, status, nameLike, type, contextId);
        sql.append(" ORDER BY name, mem_id LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);
        return jdbc.queryForList(sql.toString(), params.toArray());
    }

    /** 任务清单计数（过滤面同 {@link #schedRows}）。 */
    public long countScheds(String status, String nameLike, String type, String contextId) {
        StringBuilder sql = new StringBuilder(
                "SELECT count(*) FROM memories WHERE status = 'active' AND jsonb_exists(meta, 'schedule')");
        List<Object> params = new ArrayList<>();
        appendSchedFilters(sql, params, status, nameLike, type, contextId);
        Long total = jdbc.queryForObject(sql.toString(), Long.class, params.toArray());
        return total == null ? 0 : total;
    }

    private static void appendSchedFilters(StringBuilder sql, List<Object> params,
                                           String status, String nameLike, String type, String contextId) {
        if (status != null && !status.isBlank()) {
            sql.append(" AND meta->>'status' = ?");
            params.add(status);
        }
        if (nameLike != null && !nameLike.isBlank()) {
            sql.append(" AND name ILIKE ?");
            params.add("%" + nameLike + "%");
        }
        if (type != null && !type.isBlank()) {
            sql.append(" AND meta->'schedule'->>'type' = ?");
            params.add(type);
        }
        if (contextId != null && !contextId.isBlank()) {
            // subtree：本 context 精确命中 + 任意深度子层（'/'+ 前缀）；LIKE 按字符前缀匹配
            sql.append(" AND (context_id = ? OR context_id LIKE ?)");
            params.add(contextId);
            params.add(contextId + "/%");
        }
    }

    /** 状态翻转（destroyed 终态）；向量删除与 outbox delete 由调用方走各自仓库（三步同事务）。 */
    public void markDestroyed(String memId, long now) {
        jdbc.update("UPDATE memories SET status = 'destroyed', updated_at = ? WHERE mem_id = ?", now, memId);
    }

    /** 域清单清账扫描面（forget 联动）：同 context 的清单条目（is + meta.cognitive=domain-summary，
     *  active 限定）——清单是晋升收尾落的文本快照，成员销毁后由销毁流剥行 / 清清单。 */
    public List<Map<String, Object>> domainListRows(String contextId) {
        return jdbc.queryForList("""
                SELECT mem_id, name, doc FROM memories
                WHERE context_id = ? AND kind = 'is' AND status = 'active'
                  AND meta->>'cognitive' = 'domain-summary'
                ORDER BY name
                """, contextId);
    }

    /** 域清单 doc 重写（forget 清账）：口径同 updateVersioned（version 递增保持单调、
     *  emb 重置 pending 由 outbox index 承接）。 */
    public int updateDoc(String memId, String doc, long now) {
        return jdbc.update("""
                UPDATE memories
                SET doc = ?, version = version + 1, emb_status = 'pending', updated_at = ?
                WHERE mem_id = ?
                """, doc, now, memId);
    }

    /** 晋升退役（口径同 destroy，多一个墓碑溯源键）：status 翻转 + meta.promoted_to 指向晋升
     *  目标新行——与新行 promoted_from 成环，墓碑可直达活行。与克隆同事务调用（要么同成要么
     *  同滚）；向量删除与 outbox delete 仍由调用方走各自仓库（同 destroy 三步）。 */
    public void retirePromotedSource(String memId, String promotedTo, long now) {
        jdbc.update("""
                UPDATE memories
                SET status = 'destroyed',
                    meta = jsonb_set(meta, '{promoted_to}', to_jsonb(?::text)),
                    updated_at = ?
                WHERE mem_id = ?
                """, promotedTo, now, memId);
    }

    /** function 分发口取值（按 id）：value 原文 + meta 原文 + version（active 限定——分发口不给死代码）。 */
    public List<Map<String, Object>> functionRowById(String memId) {
        return jdbc.queryForList("""
                SELECT mem_id, name, kind, value, meta::text AS meta_json, version
                FROM memories WHERE mem_id = ? AND status = 'active'
                """, memId);
    }

    /** function 分发口取值（按 context+name；调用方沿链逐层首个命中——链序即遮蔽优先级）。 */
    public List<Map<String, Object>> functionRowByName(String contextId, String name) {
        return jdbc.queryForList("""
                SELECT mem_id, name, kind, value, meta::text AS meta_json, version
                FROM memories WHERE context_id = ? AND name = ? AND status = 'active'
                """, contextId, name);
    }

    /** 索引管线源行（doc + status；destroyed / 缺行由调用方跳过——防僵尸复活）。 */
    public List<Map<String, Object>> docAndStatus(String memId) {
        return jdbc.queryForList("SELECT doc, status FROM memories WHERE mem_id = ?", memId);
    }

    /** 向量落库成功标记（emb_status + 模型名，换模型对账用）。 */
    public void markEmbSuccess(String memId, String model) {
        jdbc.update("UPDATE memories SET emb_status = 'success', emb_model = ? WHERE mem_id = ?", model, memId);
    }

    /** 向量失败标记（destroyed 行不动——死行保持 destroy 语义）。 */
    public void markEmbFailed(String memId) {
        jdbc.update("UPDATE memories SET emb_status = 'failed' WHERE mem_id = ? AND status <> 'destroyed'", memId);
    }

    /** 位置参数占位串（?, ?, …）。 */
    private static String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }
}
