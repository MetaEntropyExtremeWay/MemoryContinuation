package com.meew.service.schedule;

import java.util.Set;

/** 调度面共享的合法值域：清单过滤与运行时校验同源，避免两处枚举漂移。 */
public final class ScheduleValues {

    public static final Set<String> SCHEDULE_TYPES = Set.of("cron", "at", "every");

    public static final Set<String> TASK_STATUSES =
            Set.of("armed", "fired", "running", "done", "failed", "suspended");

    private ScheduleValues() {
    }
}
