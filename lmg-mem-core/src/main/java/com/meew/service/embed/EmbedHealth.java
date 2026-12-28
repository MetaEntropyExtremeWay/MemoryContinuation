package com.meew.service.embed;

import org.springframework.boot.actuate.health.Health;

/**
 * embedding 装配态单点快照（provider + 启动探活结果），经 health 端点暴露：
 * stub = up 带非语义标注（开发形态明示）；openai 探活成败 = up / down（down 带原因）。
 * 探活只在装配时做一次（重启才刷新）；查询 / 写入路径的运行期降级另有
 * search 响应 degraded 字段与各自日志，不在此叠加。
 */
public final class EmbedHealth {

    private final String provider;
    private volatile boolean probed;
    private volatile boolean probeOk;
    private volatile String probeError;
    private volatile long probeMs = -1;

    public EmbedHealth(String provider) {
        this.provider = provider;
    }

    public void markProbe(boolean ok, String error) {
        markProbe(ok, error, -1);
    }

    public void markProbe(boolean ok, String error, long probeMs) {
        this.probed = true;
        this.probeOk = ok;
        this.probeError = error;
        this.probeMs = probeMs;
    }

    public Health toHealth() {
        if ("stub".equalsIgnoreCase(provider)) {
            return Health.up()
                    .withDetail("provider", "stub")
                    .withDetail("note", "deterministic hash vectors — no semantic recall")
                    .build();
        }
        if (!probed) {
            return Health.unknown().withDetail("provider", provider).build();
        }
        Health.Builder b = probeOk ? Health.up() : Health.down();
        b.withDetail("provider", provider);
        if (probeMs >= 0) {
            b.withDetail("probeMs", probeMs);
        }
        if (probeError != null) {
            b.withDetail("probeError", probeError);
        }
        return b.build();
    }
}
