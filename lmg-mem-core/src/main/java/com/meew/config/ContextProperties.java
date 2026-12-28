package com.meew.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * contexts 树管理参数（缺省与 env 覆盖见 application.yml）。
 * layers = 可建 layer 白名单（开放枚举：新 layer 的门槛是配套
 * 生命周期策略，先经配置准入）。root 在白名单内（合法词汇）但创建侧
 * 另行拒建——根是种子节点（parent NULL 专属）。
 */
@ConfigurationProperties(prefix = "lmg.mem.contexts")
public record ContextProperties(List<String> layers) {

    public ContextProperties {
        if (layers == null || layers.isEmpty()) {
            layers = List.of("root", "project", "session");
        }
    }
}
