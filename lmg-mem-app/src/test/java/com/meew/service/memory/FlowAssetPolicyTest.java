package com.meew.service.memory;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** flow 资产写面策略：槽位去重保序、签名确定性、管理键集合与初始字段。 */
class FlowAssetPolicyTest {

    @Test
    void slotsDedupePreserveFirstSeenOrder() {
        List<String> slots = FlowAssetPolicy.extractInputSlots(
                "(task \"t\" (code (list input.root input.n input.root)))");
        assertThat(slots).containsExactly("root", "n");
        assertThat(FlowAssetPolicy.extractInputSlots("no slots here")).isEmpty();
        assertThat(FlowAssetPolicy.extractInputSlots(null)).isEmpty();
    }

    @Test
    void signatureIsStableHexAndDriftsWithMeaning() {
        List<String> slots = List.of("root", "n");
        String sig = FlowAssetPolicy.signature("scan-dir", slots, "扫描目录");
        assertThat(sig).matches("[0-9a-f]{16}").isEqualTo(
                FlowAssetPolicy.signature("scan-dir", slots, "扫描目录"));
        assertThat(FlowAssetPolicy.signature("scan-dir", slots, "扫描目录 v2")).isNotEqualTo(sig);
        assertThat(FlowAssetPolicy.signature("scan-dir-2", slots, "扫描目录")).isNotEqualTo(sig);
    }

    @Test
    void initialFieldsAreServerManagedDefaults() {
        Map<String, Object> meta = new LinkedHashMap<>();
        FlowAssetPolicy.applyInitialFields(meta, "scan-dir", "(task (code input.root))", "扫描", 123L);
        assertThat(meta).containsEntry("flow_status", "candidate")
                .containsEntry("success_streak", 0)
                .containsEntry("fallback_count", 0)
                .containsEntry("mis_hit_count", 0)
                .containsEntry("last_verified_at", 123L)
                .containsEntry("slots", List.of("root"));
        assertThat((String) meta.get("signature_hash")).matches("[0-9a-f]{16}");
        assertThat(FlowAssetPolicy.managedKeys()).contains("signature_hash", "slots", "flow_status");
    }
}
