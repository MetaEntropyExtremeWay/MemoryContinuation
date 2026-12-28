package com.meew.config;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Outbox 积压可见性：/actuator/health 增 outbox 分量（pending 积压 / dead 死信数），
 * 双队列各自报数——条目面（outbox_event）为 pending/dead，原文层（verbatim_outbox）
 * 为 verbatim_pending/verbatim_dead。状态恒 UP——积压与死信是数据级告警（Worker 侧
 * ERROR log 已即时告警），不构成服务不可用；此处给运维一个可轮询的量面
 * （dead > 0 即需人工介入）。
 */
@Component
public class OutboxHealthIndicator implements HealthIndicator {

    private final JdbcTemplate jdbc;

    public OutboxHealthIndicator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Health health() {
        long pending = jdbc.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE status = 'pending'", Long.class);
        long dead = jdbc.queryForObject(
                "SELECT count(*) FROM outbox_event WHERE status = 'dead'", Long.class);
        long vbPending = jdbc.queryForObject(
                "SELECT count(*) FROM verbatim_outbox WHERE status = 'pending'", Long.class);
        long vbDead = jdbc.queryForObject(
                "SELECT count(*) FROM verbatim_outbox WHERE status = 'dead'", Long.class);
        return Health.up().withDetail("pending", pending).withDetail("dead", dead)
                .withDetail("verbatim_pending", vbPending).withDetail("verbatim_dead", vbDead).build();
    }
}
