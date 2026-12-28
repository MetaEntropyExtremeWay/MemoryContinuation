package com.meew.config;

import com.meew.spi.AccessPolicy;
import com.meew.spi.AllowAllAccessPolicy;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 扩展点缺省装配：无自定义 AccessPolicy bean 时注册全放行策略——单机版零行为差。
 * 装配层（托管 / 多租户部署）定义自己的 AccessPolicy bean 即整体替换缺省。
 * 注册为自动配置（见 META-INF/spring/…AutoConfiguration.imports）而非组件扫描：
 * 缺省退让必须晚于全部用户 bean 求值，@ConditionalOnMissingBean 才可靠。
 */
@AutoConfiguration
public class SpiConfig {

    @Bean
    @ConditionalOnMissingBean(AccessPolicy.class)
    public AccessPolicy accessPolicy() {
        return new AllowAllAccessPolicy();
    }
}
