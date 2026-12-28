package com.meew.repository;

import com.meew.exception.BadRequestException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * contexts 表数据访问 + context 链闭包（全服务作用域语义的单点实现——
 * search / load-context / get 按名取 / list 沿链浏览共用）。
 * 链闭包：起点沿 parent 向上到根（父指针树，path 数组防环，不跨兄弟）；
 * 空结果 = 未知 context——统一 400（读侧作用域与写路径口径一致）。
 */
@Repository
public class ContextRepository {

    /** contexts 节点行（create / get / chain 共用形状）。 */
    public record Node(String contextId, String parentId, String layer, String label, long createdAt) {}

    private final JdbcTemplate jdbc;

    public ContextRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 作用域链闭包（起点→根）；空 = 未知 context_id，抛 400。 */
    public List<String> chainIds(String contextId) {
        List<String> chain = jdbc.queryForList("""
                WITH RECURSIVE chain(context_id, parent_id, path) AS (
                    SELECT context_id, parent_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, c.parent_id, ch.path || c.context_id
                    FROM contexts c JOIN chain ch ON c.context_id = ch.parent_id
                    WHERE c.context_id <> ALL(ch.path)
                )
                SELECT context_id FROM chain
                """, String.class, contextId);
        if (chain.isEmpty()) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        return chain;
    }

    /** 作用域链闭包，自根向叶有序（根在最前；起点自身在最后）；空 = 未知 context_id，抛 400。
     *  chainIds 不保证顺序（调用方只拿它当作用域集合）；要按「所在层离根多远」排序的读面用这一条——
     *  load-context 的恒注入区按层序呈现（共享范围大的层在前）。 */
    public List<String> chainTopDown(String contextId) {
        List<String> chain = jdbc.queryForList("""
                WITH RECURSIVE chain(context_id, parent_id, path) AS (
                    SELECT context_id, parent_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, c.parent_id, ch.path || c.context_id
                    FROM contexts c JOIN chain ch ON c.context_id = ch.parent_id
                    WHERE c.context_id <> ALL(ch.path)
                )
                SELECT context_id FROM chain ORDER BY array_length(path, 1) DESC
                """, String.class, contextId);
        if (chain.isEmpty()) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        return chain;
    }

    /** 子树闭包（起点→全部后代，含自身）：链闭包的向下镜像，跨会话读面的作用域单点
     *  （project 起点即「本 project 及其全部 session」）；空 = 未知 context，抛 400 同口径。 */
    public List<String> treeIds(String contextId) {
        List<String> tree = jdbc.queryForList("""
                WITH RECURSIVE tree(context_id, path) AS (
                    SELECT context_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, t.path || c.context_id
                    FROM contexts c JOIN tree t ON c.parent_id = t.context_id
                    WHERE c.context_id <> ALL(t.path)
                )
                SELECT context_id FROM tree
                """, String.class, contextId);
        if (tree.isEmpty()) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        return tree;
    }

    public boolean exists(String contextId) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM contexts WHERE context_id = ?", Integer.class, contextId);
        return n != null && n > 0;
    }

    /** 节点 layer；未知 context 返回 null（400 语义由调用方决定）。 */
    public String layerOf(String contextId) {
        List<String> layers = jdbc.queryForList(
                "SELECT layer FROM contexts WHERE context_id = ?", String.class, contextId);
        return layers.isEmpty() ? null : layers.get(0);
    }

    /** 单节点查询；不存在返回 null。 */
    public Node find(String contextId) {
        List<Node> rows = jdbc.query("""
                SELECT context_id, parent_id, layer, label, created_at
                FROM contexts WHERE context_id = ?
                """, (rs, i) -> new Node(
                rs.getString("context_id"),
                rs.getString("parent_id"),
                rs.getString("layer"),
                rs.getString("label"),
                rs.getLong("created_at")), contextId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void insert(String contextId, String parentId, String layer, String label, long createdAt) {
        jdbc.update("INSERT INTO contexts (context_id, parent_id, layer, label, created_at) VALUES (?, ?, ?, ?, ?)",
                contextId, parentId, layer, label, createdAt);
    }

    /** 子树硬删计数（各面各自的删除行数；verbatim_vec 经 FK 级联不单列）。 */
    public record SubtreeCounts(int contexts, int memories, int vectors, int outboxes,
                                int verbatims, int verbatimOutboxes) {}

    /**
     * 硬删 context 子树（含后代）及其全部引用行：memories_vec → outbox_event →
     * memories → verbatim_outbox → memories_verbatim（verbatim_vec 级联）→ contexts，
     * 引用方先行、同事务由调用方（服务层 @Transactional）保证。
     * 内部运维面（无 HTTP 口）；幂等——未知 context 返回全零计数。
     * 与 destroy 的软删（tombstone + 审计）是两条语义：这是行级清除，不留墓碑。
     */
    public SubtreeCounts deleteSubtree(String contextId) {
        int vectors = jdbc.update("""
                WITH RECURSIVE subtree(context_id, path) AS (
                    SELECT context_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, s.path || c.context_id
                    FROM contexts c JOIN subtree s ON c.parent_id = s.context_id
                    WHERE c.context_id <> ALL(s.path)
                )
                DELETE FROM memories_vec WHERE mem_id IN (
                    SELECT mem_id FROM memories WHERE context_id IN (SELECT context_id FROM subtree))
                """, contextId);
        int outboxes = jdbc.update("""
                WITH RECURSIVE subtree(context_id, path) AS (
                    SELECT context_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, s.path || c.context_id
                    FROM contexts c JOIN subtree s ON c.parent_id = s.context_id
                    WHERE c.context_id <> ALL(s.path)
                )
                DELETE FROM outbox_event WHERE mem_id IN (
                    SELECT mem_id FROM memories WHERE context_id IN (SELECT context_id FROM subtree))
                """, contextId);
        int memories = jdbc.update("""
                WITH RECURSIVE subtree(context_id, path) AS (
                    SELECT context_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, s.path || c.context_id
                    FROM contexts c JOIN subtree s ON c.parent_id = s.context_id
                    WHERE c.context_id <> ALL(s.path)
                )
                DELETE FROM memories WHERE context_id IN (SELECT context_id FROM subtree)
                """, contextId);
        int verbatimOutboxes = jdbc.update("""
                WITH RECURSIVE subtree(context_id, path) AS (
                    SELECT context_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, s.path || c.context_id
                    FROM contexts c JOIN subtree s ON c.parent_id = s.context_id
                    WHERE c.context_id <> ALL(s.path)
                )
                DELETE FROM verbatim_outbox WHERE vb_id IN (
                    SELECT vb_id FROM memories_verbatim WHERE context_id IN (SELECT context_id FROM subtree))
                """, contextId);
        int verbatims = jdbc.update("""
                WITH RECURSIVE subtree(context_id, path) AS (
                    SELECT context_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, s.path || c.context_id
                    FROM contexts c JOIN subtree s ON c.parent_id = s.context_id
                    WHERE c.context_id <> ALL(s.path)
                )
                DELETE FROM memories_verbatim WHERE context_id IN (SELECT context_id FROM subtree)
                """, contextId);
        int deleted = jdbc.update("""
                WITH RECURSIVE subtree(context_id, path) AS (
                    SELECT context_id, ARRAY[context_id] FROM contexts WHERE context_id = ?
                    UNION ALL
                    SELECT c.context_id, s.path || c.context_id
                    FROM contexts c JOIN subtree s ON c.parent_id = s.context_id
                    WHERE c.context_id <> ALL(s.path)
                )
                DELETE FROM contexts WHERE context_id IN (SELECT context_id FROM subtree)
                """, contextId);
        return new SubtreeCounts(deleted, memories, vectors, outboxes, verbatims, verbatimOutboxes);
    }
}
