package com.meew.service.memory;

import java.util.Set;

/** 记忆 kind / status 的合法值域（写面校验与查询面共用，避免两处枚举漂移）。 */
public final class MemoryKinds {

    public static final Set<String> KINDS = Set.of("is", "defn", "funcall", "flow");
    public static final Set<String> STATUSES = Set.of("active", "archived", "destroyed");

    private MemoryKinds() {
    }
}
