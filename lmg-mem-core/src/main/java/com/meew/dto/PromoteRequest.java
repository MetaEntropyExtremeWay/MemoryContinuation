package com.meew.dto;

import java.util.List;

/** POST /lifecycle/promote 请求体：mem_ids（scan 候选中评估通过的子集）；target 缺省 /root/main。 */
public record PromoteRequest(List<String> mem_ids, String target) {}
