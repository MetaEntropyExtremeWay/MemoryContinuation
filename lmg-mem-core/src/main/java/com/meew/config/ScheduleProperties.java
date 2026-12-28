package com.meew.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 定时任务域配置（前缀 lmg.mem.schedule）。
 *
 * @param runsRetention   每任务执行历史滚动保留条数（写入时顺带清理超额旧行；
 *                        1 = 只留最新一条，0 视为非法回落缺省）
 * @param eventsRetention 任务 meta.events 滚动事件保留条数（调度核运行时补丁追加时截尾；
 *                        0 视为非法回落缺省）
 */
@ConfigurationProperties(prefix = "lmg.mem.schedule")
public record ScheduleProperties(Integer runsRetention, Integer eventsRetention) {

    public ScheduleProperties {
        if (runsRetention == null || runsRetention < 1) {
            runsRetention = 200;
        }
        if (eventsRetention == null || eventsRetention < 1) {
            eventsRetention = 50;
        }
    }
}
