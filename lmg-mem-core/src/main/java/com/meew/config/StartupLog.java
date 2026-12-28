package com.meew.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 启动摘要一行：端口 / 数据库 / embed provider / PG 是否本服务自管 /
 * 后台 job 开关——起来的是什么形态一眼可辨（诊断与验收的第一落点）。
 * 不记密钥（api-key 永不进日志）。
 */
@Component
public class StartupLog {

    private static final Logger log = LoggerFactory.getLogger(StartupLog.class);

    private final Environment env;

    public StartupLog(Environment env) {
        this.env = env;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        String pgDir = System.getenv("LMG_MEM_PG_DIR");
        log.info("lmg-mem ready: port={} db={} embed[provider={} model={}] pg-managed={} worker={}",
                env.getProperty("server.port", "8080"),
                env.getProperty("spring.datasource.url", "?"),
                env.getProperty("lmg.mem.embed.provider", "stub"),
                env.getProperty("lmg.mem.embed.model", ""),
                pgDir != null && !pgDir.isBlank(),
                env.getProperty("lmg.mem.worker.enabled", "true"));
    }
}
