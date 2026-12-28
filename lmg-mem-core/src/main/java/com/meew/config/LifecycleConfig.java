package com.meew.config;

import com.meew.service.policy.LifecyclePolicy;
import com.meew.service.policy.impl.DefaultLifecyclePolicy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 治理插件外挂点（「进程内插件」形态）：缺省策略经
 * {@code @ConditionalOnMissingBean} 注册——容器里出现任何别的
 * {@link LifecyclePolicy} bean（治理插件）即自动顶替缺省，核心域与
 * 配置零改动。
 *
 * <p>缺省策略注册前过恒注入区冻结护栏（{@link DefaultLifecyclePolicy#validateAmbientGuard}）：
 * 违反即 BeanCreationException 拒启（fail fast——运行中途才发现恒注入区冻结已不可逆）。
 * 治理插件顶替时不校验：插件自持生命周期语义，护栏归插件职责。
 */
@Configuration
public class LifecycleConfig {

    @Bean
    @ConditionalOnMissingBean(LifecyclePolicy.class)
    public DefaultLifecyclePolicy defaultLifecyclePolicy(LifecycleProperties props) {
        DefaultLifecyclePolicy policy = new DefaultLifecyclePolicy(props);
        policy.validateAmbientGuard(props);
        return policy;
    }
}
