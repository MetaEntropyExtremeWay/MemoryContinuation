package com.meew.service.memory;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 通用 meta 策略：管理键剥离/告警、approved 晋级语义、乐观锁读数。 */
class MemoryMetaPolicyTest {

    @Test
    void stripManagedRemovesServerKeysAndWarnsOnlyForOpaque() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("version", 3);
        meta.put("activation", 0.9);
        meta.put("promoted_from", "parent");
        meta.put("flow_status", "stable");
        meta.put("signature_hash", "fake");
        meta.put("approved", true);
        meta.put("custom", "kept");

        AtomicInteger warns = new AtomicInteger();
        Map<String, Object> out = MemoryMetaPolicy.stripManaged(meta, key -> warns.incrementAndGet());

        assertThat(out).containsEntry("approved", true).containsEntry("custom", "kept")
                .doesNotContainKeys("version", "activation", "promoted_from", "flow_status", "signature_hash");
        assertThat(warns.get()).isEqualTo(2); // activation + promoted_from 是不透明键，留痕
    }

    @Test
    void applyApprovalOnlyPromotesExplicitTrue() {
        Map<String, Object> out = new LinkedHashMap<>();
        MemoryMetaPolicy.applyApproval(Map.of("approved", true), out);
        assertThat(out).containsEntry("approved", true).containsEntry("activation", 1.0);

        Map<String, Object> untouched = new LinkedHashMap<>();
        MemoryMetaPolicy.applyApproval(Map.of("approved", false), untouched);
        assertThat(untouched).isEmpty();
        MemoryMetaPolicy.applyApproval(null, untouched);
        assertThat(untouched).isEmpty();
    }

    @Test
    void valueAndNumberAreNullSafe() {
        assertThat(MemoryMetaPolicy.value(null, "version")).isNull();
        assertThat(MemoryMetaPolicy.value(Map.of("version", 2), "version")).isEqualTo(2);
        assertThat(MemoryMetaPolicy.number(null)).isNull();
        assertThat(MemoryMetaPolicy.number("3")).isNull();
        assertThat(MemoryMetaPolicy.number(3L)).isEqualTo(3);
    }
}
