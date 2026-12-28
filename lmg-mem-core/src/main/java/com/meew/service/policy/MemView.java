package com.meew.service.policy;

import java.util.Map;

/** 决策钩子入参：候选记忆的快照（mem 基本列 + 直属 layer + meta），不含 JDBC 依赖。 */
public record MemView(String memId, String contextId, String kind, String name,
                      String layer, double activation, Map<String, Object> meta) {}
