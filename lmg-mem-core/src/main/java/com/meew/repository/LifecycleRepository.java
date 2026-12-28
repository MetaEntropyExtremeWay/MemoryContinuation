package com.meew.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 生命周期 SQL 面：强化 / 失败标记 / 逐层衰减 / GC 候选 / 晋升源行与候选 /
 * 会话评估标。策略参数（δ、阈值、衰减天数）与治理裁决在 LifecycleService，
 * 此处只收执行；行以原始形状返回，记录形状归服务。
 */
@Repository
public class LifecycleRepository {

    private final JdbcTemplate jdbc;

    public LifecycleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 命中强化：+δ 封顶 1.0，同时 bump updated_at（freshness = 最后使用语义）；active 行限定。 */
    public void reinforce(Collection<String> memIds, double dfltActivation, double delta, long now) {
        List<Object> params = new ArrayList<>();
        params.add(dfltActivation);
        params.add(delta);
        params.add(now);
        params.addAll(memIds);
        jdbc.update("""
                        UPDATE memories SET
                          meta = jsonb_set(meta, '{activation}',
                              to_jsonb(LEAST(1.0, COALESCE((meta->>'activation')::float8, ?) + ?))),
                          updated_at = ?
                        WHERE mem_id IN (%s) AND status = 'active'
                        """.formatted(placeholders(memIds.size())), params.toArray());
    }

    /**
     * 恒注入区注入强化（弱档）：+δ 封顶 1.0 并写 meta.last_ambient_ms，**冷却过滤在
     * SQL**（上次注入强化距今不足 cooldown 的行本轮不动）——三个消费口（exo 会话级
     * load_context / daemon prefill 每回合 / 服务端 GET）并发调用也被同一行级冷却
     * 覆盖，护栏分母不可绕开。与命中强化（{@link #reinforce}）的关键差别：**不 bump
     * updated_at**——updated_at 是「最后真实使用」语义（freshness / 衰减基准），被注入
     * 不是被使用，bump 会让恒注入区成员伪装「近期活跃」并把 freshness 反馈进冻结数学。
     */
    public void reinforceAmbient(Collection<String> memIds, double dfltActivation, double delta,
                                 long cooldownMs, long now) {
        List<Object> params = new ArrayList<>();
        params.add(dfltActivation);
        params.add(delta);
        params.add(now);
        params.addAll(memIds);
        params.add(now - cooldownMs); // 冷却阈值占位符在 IN 清单之后（按 SQL 占位顺序绑定）
        jdbc.update("""
                        UPDATE memories SET
                          meta = jsonb_set(
                              jsonb_set(meta, '{activation}',
                                  to_jsonb(LEAST(1.0, COALESCE((meta->>'activation')::float8, ?) + ?))),
                              '{last_ambient_ms}', to_jsonb(?::bigint))
                        WHERE mem_id IN (%s) AND status = 'active'
                          AND COALESCE((meta->>'last_ambient_ms')::bigint, 0) <= ?
                        """.formatted(placeholders(memIds.size())), params.toArray());
    }

    /** 失败上报定位（按 id）：含 JOIN contexts 的 layer（策略参数按层取）；active 行限定。 */
    public List<Map<String, Object>> failureRowById(String memId) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.kind, m.meta::text AS meta_json, c.layer
                FROM memories m JOIN contexts c ON c.context_id = m.context_id
                WHERE m.mem_id = ? AND m.status = 'active'
                """, memId);
    }

    /** 失败上报定位（按 context+name）。 */
    public List<Map<String, Object>> failureRowByName(String contextId, String name) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.kind, m.meta::text AS meta_json, c.layer
                FROM memories m JOIN contexts c ON c.context_id = m.context_id
                WHERE m.context_id = ? AND m.name = ? AND m.status = 'active'
                """, contextId, name);
    }

    /** failed_count / deprecated 两键一次写回。 */
    public void updateFailureFlags(String memId, int failed, boolean deprecated) {
        jdbc.update("""
                UPDATE memories SET meta = jsonb_set(
                      jsonb_set(meta, '{failed_count}', to_jsonb(?::int)),
                      '{deprecated}', to_jsonb(?::boolean))
                WHERE mem_id = ?
                """, failed, deprecated, memId);
    }

    /** 显式过时定位（按 id）：active 全 kind——事实过时与技能失效同一语义面。 */
    public List<Map<String, Object>> deprecateRowById(String memId) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.context_id, m.kind, m.name
                FROM memories m
                WHERE m.mem_id = ? AND m.status = 'active'
                """, memId);
    }

    /** 显式打 deprecated（与失败标记同一 meta 管理键；读侧查询期取值，无需 outbox 重索引）。 */
    public void markDeprecated(String memId, boolean deprecated) {
        jdbc.update("""
                UPDATE memories SET meta = jsonb_set(meta, '{deprecated}', to_jsonb(?::boolean))
                WHERE mem_id = ?
                """, deprecated, memId);
    }

    /** 有 active 记忆的 layer 全集（sweep 逐层驱动）。 */
    public List<String> activeLayers() {
        return jdbc.queryForList("""
                SELECT DISTINCT c.layer FROM contexts c
                JOIN memories m ON m.context_id = c.context_id
                WHERE m.status = 'active' ORDER BY 1
                """, String.class);
    }

    /**
     * 逐 (layer,kind) 指数衰减：基准 GREATEST(last_decay_ms, updated_at)——防重复按全 Δt
     * 复合衰减（强化 bump updated_at → 基准前移 → 用过的少衰减）。参与与否由调用方按
     * 生效参数（exempt 格跳过）逐 kind 驱动；flow 不进此管线——资产生命周期走自有键组
     * （flow_status / last_verified_at），activation 是展示位无用进废退语义。
     */
    public void decayLayer(String layer, String kind, double dfltActivation, long now, double decayDays) {
        jdbc.update("""
                        UPDATE memories m SET meta = jsonb_set(
                              jsonb_set(m.meta, '{activation}', to_jsonb(
                                  COALESCE((m.meta->>'activation')::float8, ?)
                                  * exp(-( ?::bigint - GREATEST(COALESCE((m.meta->>'last_decay_ms')::bigint, 0),
                                                               m.updated_at) )::float8
                                         / ( ?::float8 * 86400000.0)))),
                              '{last_decay_ms}', to_jsonb(?::bigint))
                        FROM contexts c
                        WHERE c.context_id = m.context_id AND c.layer = ? AND m.status = 'active'
                          AND m.kind = ?
                        """,
                dfltActivation, now, decayDays, now, layer, kind);
    }

    /**
     * GC 候选：layer 内该 kind activation 跌破阈值的 active 行（依赖反查与治理裁决在
     * 服务层；参与与否由调用方按生效参数逐 kind 驱动——exempt 格不进候选）。
     * flow 不走此管线（activation 阈值是事实/技能的用进废退判据）——资产自动销毁的
     * 唯一通道是 candidate TTL（{@link #flowExpungeCandidates}）。
     * 域清单条目（meta.cognitive='domain-summary'）豁免：派生索引只衰减不物理销毁——
     * 无强化来源（同源附带读是直查不强化），照 GC 线会在数月内被系统性饿死，销毁后
     * 不可查、同域重建丢旧行；衰减仅影响 load-context 排序，不影响附带直查。
     * 布防中的定时任务（meta 带 schedule 且 meta.status=armed）豁免：未触发的任务
     * 不因无活跃度被自然遗忘——显式死亡通道是 deadline 收尸（{@link #expiredTaskRows}），
     * fired / done / suspended 照常参与衰减（calls / activation 让高频任务自然存活）。
     */
    public List<Map<String, Object>> expungeCandidates(String layer, String kind,
                                                       double dfltActivation, double gcThreshold) {
        return jdbc.queryForList("""
                        SELECT m.mem_id, m.context_id, m.kind, m.name, m.meta::text AS meta_json, c.layer
                        FROM memories m JOIN contexts c ON c.context_id = m.context_id
                        WHERE m.status = 'active' AND c.layer = ? AND m.kind = ?
                          AND COALESCE((m.meta->>'activation')::float8, ?) < ?
                          AND (m.meta->>'cognitive' IS DISTINCT FROM 'domain-summary')
                          AND NOT (jsonb_exists(m.meta, 'schedule') AND m.meta->>'status' = 'armed')
                        ORDER BY m.mem_id
                        """,
                layer, kind, dfltActivation, gcThreshold);
    }

    /**
     * flow 资产 GC 候选：candidate 态且 last_verified_at 超过 TTL 截点的 active 行。
     * flow_status 缺省按 candidate（写面建行即落 'candidate'，此兜底防手工灌入的脏行
     * 永生）；last_verified_at 非数值时回退 updated_at（同上防脏值让 sweep 崩——
     * jsonb_typeof 前置，与 {@link #expiredTaskRows} 同款布防）。stable / deprecated
     * 不自动销毁（稳定资产与运营下架不属自动遗忘面）；依赖反查与治理裁决在服务层，
     * 与普通管线同款。
     */
    public List<Map<String, Object>> flowExpungeCandidates(long ttlBefore) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.context_id, m.kind, m.name, m.meta::text AS meta_json, c.layer
                FROM memories m JOIN contexts c ON c.context_id = m.context_id
                WHERE m.status = 'active' AND m.kind = 'flow'
                  AND COALESCE(m.meta->>'flow_status', 'candidate') = 'candidate'
                  AND CASE WHEN jsonb_typeof(m.meta->'last_verified_at') = 'number'
                           THEN (m.meta->>'last_verified_at')::numeric
                           ELSE m.updated_at END < ?
                ORDER BY m.mem_id
                """, ttlBefore);
    }

    /** deadline 到期的任务条目（无条件收尸候选，含 armed——一次性任务错过后走显式
     *  死亡通道，不靠衰减）。jsonb_typeof 前置过滤非数值 deadline（写面已校验类型，
     *  此处防手工 SQL 灌入的脏值让整个 sweep 崩）。 */
    public List<Map<String, Object>> expiredTaskRows(long now) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.context_id, m.kind, m.name, m.meta::text AS meta_json, c.layer
                FROM memories m JOIN contexts c ON c.context_id = m.context_id
                WHERE m.status = 'active'
                  AND jsonb_exists(m.meta, 'schedule')
                  AND jsonb_typeof(m.meta->'deadline') = 'number'
                  AND (m.meta->>'deadline')::numeric <= ?
                ORDER BY m.mem_id
                """, now);
    }

    /** 晋升候选：context 内 activation 高于该层阈值的 active 行；meta.approved 豁免门槛
     *  （显式提交面的预批准条目——衰减 tick 会把 1.0 拉低于阈值，但批准的语义是「人工已
     *  认可」，不应因时间流逝无声掉出晋升通道；doc 全文——评估侧要完整语义）。 */
    public List<Map<String, Object>> promotionCandidates(String contextId, double threshold) {
        return jdbc.queryForList("""
                SELECT mem_id, name, kind, doc, meta::text AS meta_json,
                       COALESCE((meta->>'activation')::float8, 0.6) AS activation
                FROM memories
                WHERE context_id = ? AND status = 'active'
                  AND (COALESCE((meta->>'activation')::float8, 0.6) > ? OR meta->>'approved' = 'true')
                ORDER BY activation DESC, mem_id
                """, contextId, threshold);
    }

    /** 晋升源行（按 id）：active 限定，含 value 原文与源 layer（克隆与治理钩子都要）。 */
    public List<Map<String, Object>> promoteSourceRow(String memId) {
        return jdbc.queryForList("""
                SELECT m.mem_id, m.context_id, m.kind, m.name, m.doc, m.value,
                       m.meta::text AS meta_json, c.layer
                FROM memories m JOIN contexts c ON c.context_id = m.context_id
                WHERE m.mem_id = ? AND m.status = 'active'
                """, memId);
    }

    /** 会话评估打标（幂等：ON CONFLICT DO NOTHING——重复 mark 不改首次时间）。 */
    public void insertEvaluated(String contextId, long now) {
        jdbc.update("""
                INSERT INTO session_eval (context_id, evaluated_at) VALUES (?, ?)
                ON CONFLICT (context_id) DO NOTHING
                """, contextId, now);
    }

    /** 评估时间回读（打标后必有行）。 */
    public Long evaluatedAt(String contextId) {
        return jdbc.queryForObject(
                "SELECT evaluated_at FROM session_eval WHERE context_id = ?", Long.class, contextId);
    }

    /** 遗留未评估 session 原始行：layer=session、有 active 记忆、未打标；created_at 升序（接力按时间先后）。 */
    public List<Map<String, Object>> unevaluatedSessionRows(int limit) {
        return jdbc.queryForList("""
                SELECT c.context_id, c.label, c.created_at,
                       (SELECT count(*) FROM memories m
                        WHERE m.context_id = c.context_id AND m.status = 'active') AS mems
                FROM contexts c
                WHERE c.layer = 'session'
                  AND EXISTS (SELECT 1 FROM memories m
                              WHERE m.context_id = c.context_id AND m.status = 'active')
                  AND NOT EXISTS (SELECT 1 FROM session_eval e WHERE e.context_id = c.context_id)
                ORDER BY c.created_at, c.context_id
                LIMIT ?
                """, limit);
    }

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
