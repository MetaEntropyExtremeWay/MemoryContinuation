package com.meew.controller;

import com.meew.service.ContextService;
import com.meew.repository.ContextRepository;
import com.meew.dto.ContextRequest;
import com.meew.dto.ContextResponse;
import com.meew.spi.AccessPolicy;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * /contexts 端点（环境帧管理）：建（幂等）。
 * 与 /memories 前缀并列——contexts 是另一资源。职责仅做 HTTP ↔ 领域层的
 * 参数搬运；校验、幂等判等、链序组装都在领域服务。
 */
@RestController
@RequestMapping("/contexts")
public class ContextsController {

    private final ContextService contexts;
    private final AccessPolicy access;

    public ContextsController(ContextService contexts, AccessPolicy access) {
        this.contexts = contexts;
        this.access = access;
    }

    /** 新节点 201；同 parent+layer 重建 200 返回既有（label 不判等）；异形 409。写权限按父节点裁决（对挂靠目标有写权才能建子帧）。 */
    @PostMapping
    public ResponseEntity<ContextResponse> create(@RequestBody ContextRequest req) {
        access.checkWriteIfPresent(req.parent_id());
        ContextService.CreateResult r = contexts.create(
                req.context_id(), req.parent_id(), req.layer(), req.label());
        return ResponseEntity.status(r.created() ? 201 : 200).body(toResponse(r.node()));
    }

    private ContextResponse toResponse(ContextRepository.Node n) {
        return new ContextResponse(n.contextId(), n.parentId(), n.layer(), n.label(), n.createdAt());
    }
}
