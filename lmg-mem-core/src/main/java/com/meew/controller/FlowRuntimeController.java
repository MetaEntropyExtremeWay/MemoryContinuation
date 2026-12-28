package com.meew.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.meew.service.FlowRuntimeService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** flow 运行结果回报：daemon 在 flowcall 成功后报 success、fallback 后报 fallback。 */
@RestController
public class FlowRuntimeController {

    private final FlowRuntimeService service;

    public FlowRuntimeController(FlowRuntimeService service) {
        this.service = service;
    }

    public record FlowRuntimeRequest(
            @JsonProperty("context_id") String contextId,
            String name,
            String result) {
    }

    @PostMapping("/flows/runtime")
    public Map<String, Object> record(@RequestBody(required = false) FlowRuntimeRequest req) {
        if (req == null) {
            throw new com.meew.exception.BadRequestException("body is required");
        }
        service.record(req.contextId(), req.name(), req.result());
        return Map.of("ok", true);
    }
}
