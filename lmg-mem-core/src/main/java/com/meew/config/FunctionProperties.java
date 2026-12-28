package com.meew.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * /memories/get body 面频控参数（缺省与 env 覆盖见 application.yml）。
 * 防刷语义而非配额：单机版无调用方身份，全局固定窗口计数。
 * rateLimit = 窗口内最大次数（0 = 关）；rateWindowMs = 窗口长度
 * （可配短至亚秒，纯为测试翻滚验证，不空等 60s）。
 */
@ConfigurationProperties(prefix = "lmg.mem.function")
public record FunctionProperties(int rateLimit, long rateWindowMs) {

    public FunctionProperties {
        if (rateLimit < 0) {
            rateLimit = 600;
        }
        if (rateWindowMs <= 0) {
            rateWindowMs = 60_000;
        }
    }
}
