package com.meew.spi;

import java.util.Set;

/**
 * 全放行策略：单机版缺省装配（见 config.SpiConfig 的 ConditionalOnMissingBean）。
 * 不裁决、visibleContexts 空集不收窄——与扩展点引入前的行为完全一致；
 * 单机版不引入任何 key / grant 依赖。
 */
public class AllowAllAccessPolicy implements AccessPolicy {

    @Override
    public void checkRead(String contextId) {
        // 单机版无租户边界：全放行
    }

    @Override
    public void checkWrite(String contextId) {
        // 全放行
    }

    @Override
    public Set<String> visibleContexts() {
        return Set.of();
    }
}
