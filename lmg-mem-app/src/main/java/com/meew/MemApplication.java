package com.meew;

import com.meew.config.PgLocalBootstrap;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * lmg-mem 入口：记忆体服务。
 *
 * 单机交付形态（env LMG_MEM_PG_DIR 指向随包便携 PG）时先做首启引导
 * （initdb / 起库 / 建库），随后 boot 起服 → Flyway 自动迁移 → Actuator 健康检查。
 * 写 / 读 API（recording / search / ...）与异步索引 Worker
 * 消费 outbox（@EnableScheduling，可经 lmg.mem.worker.enabled 关闭）。
 */
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class MemApplication {

    public static void main(String[] args) {
        PgLocalBootstrap.run();
        SpringApplication.run(MemApplication.class, args);
    }
}
