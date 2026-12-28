package com.meew.dto;

import java.util.Map;

/** POST /lifecycle/closeout-events 入队体：payload = 客户端态快照（对服务端不透明，
 *  消费端契约：injected 候选 / sessionWrites / skillUse）。 */
public record CloseoutEnqueueRequest(String context_id, Map<String, Object> payload) {}
