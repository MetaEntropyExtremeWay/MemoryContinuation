package com.meew.service;

import com.meew.config.ContextProperties;
import com.meew.repository.ContextRepository;
import com.meew.exception.BadRequestException;
import com.meew.exception.ConflictException;
import com.meew.exception.NotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * contexts 树管理（环境帧）：建（幂等）/ 节点查询 / 沿链查询。
 * 结构性单根——root 层拒建 + parent 必填必在，API 造不出第二棵树；无重挂
 * 接口故环不可能（ContextRepository 链闭包的防环 CTE 保留为兜底）。
 * 幂等判等 = parent + layer；label 不判等（差异静默返回既有值，不提供更新）。
 */
@Service
public class ContextService {

    private final ContextRepository contexts;
    private final ContextProperties cfg;

    public ContextService(ContextRepository contexts, ContextProperties cfg) {
        this.contexts = contexts;
        this.cfg = cfg;
    }

    /** created=false：幂等命中（同 parent+layer 已存在，返回既有节点原样，不更新）。 */
    public record CreateResult(ContextRepository.Node node, boolean created) {}

    @Transactional
    public CreateResult create(String contextId, String parentId, String layer, String label) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if (parentId == null || parentId.isBlank()) {
            throw new BadRequestException("parent_id is required (root is seeded, not creatable)");
        }
        if (layer == null || layer.isBlank()) {
            throw new BadRequestException("layer is required");
        }
        if (!cfg.layers().contains(layer)) {
            throw new BadRequestException(
                    "layer must be one of " + cfg.layers() + "; a new layer needs a lifecycle policy");
        }
        if ("root".equals(layer)) {
            throw new BadRequestException("layer=root is reserved for the seeded /root");
        }
        if (!contexts.exists(parentId)) {
            throw new BadRequestException("unknown parent_id: " + parentId);
        }
        ContextRepository.Node existing = contexts.find(contextId);
        if (existing != null) {
            if (existing.parentId().equals(parentId) && existing.layer().equals(layer)) {
                return new CreateResult(existing, false);
            }
            throw new ConflictException(
                    "context_id already exists with different parent/layer: " + contextId, List.of());
        }
        String safeLabel = label == null ? "" : label;
        long now = System.currentTimeMillis();
        contexts.insert(contextId, parentId, layer, safeLabel, now);
        return new CreateResult(new ContextRepository.Node(contextId, parentId, layer, safeLabel, now), true);
    }

    @Transactional(readOnly = true)
    public ContextRepository.Node get(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        ContextRepository.Node node = contexts.find(contextId);
        if (node == null) {
            throw new NotFoundException("context not found: " + contextId);
        }
        return node;
    }

    /** 沿链查询（起点→根，与作用域闭包同一链实现）；未知 context 400（全 API 统一口径）。 */
    @Transactional(readOnly = true)
    public List<ContextRepository.Node> chain(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        List<ContextRepository.Node> nodes = new ArrayList<>();
        for (String id : contexts.chainIds(contextId)) {
            ContextRepository.Node n = contexts.find(id);
            if (n != null) { // 链 id 出自 contexts 表自身，此处仅防御（并发删除暂不在处理范围）
                nodes.add(n);
            }
        }
        return nodes;
    }

    /**
     * 内部运维删除（无 HTTP 口）：硬删 context 子树及其全部引用行（mem → 向量 →
     * outbox → context 行，同一事务）。幂等——未知 / 已删 context 返回全零计数；
     * root 层拒删（结构性单根，只随实例级运维处理）。与 destroy 的软删语义并存：
     * 面向保留期清理等运维场景，不留墓碑、不经治理审批。
     */
    @Transactional
    public ContextRepository.SubtreeCounts deleteContextTree(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if ("root".equals(contexts.layerOf(contextId))) {
            throw new BadRequestException("root context is reserved: instance-level ops only");
        }
        return contexts.deleteSubtree(contextId);
    }
}
