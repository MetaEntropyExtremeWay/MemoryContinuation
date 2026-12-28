package com.meew.service.memory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 通用记忆写入的 meta 策略：服务端管理字段剥离、显式 approved 晋级语义、乐观锁读数。
 *
 * 不含 flow 专属字段（见 {@link FlowAssetPolicy}）；本类是纯函数，便于单测与读写服务共用。
 */
public final class MemoryMetaPolicy {

    /** meta 里的服务端管理 key：写入剥离（version 进物理列，生命周期字段由 /failure 与 job 维护、
     *  激活度与溯源由强化/衰减/晋升克隆维护），读出注入 version。 */
    private static final Set<String> MANAGED_META_KEYS =
            Set.of("version", "failed_count", "deprecated", "last_decay_ms", "activation", "promoted_from");

    /** 客户端不透明管理 key：透传即误用（激活度唯一合法提交面是 approved），剥离时留痕；
     *  version 是乐观锁 token、failed_count/deprecated 有显式提交语义，不在此列。 */
    private static final Set<String> OPAQUE_MANAGED_KEYS = Set.of("activation", "promoted_from");

    private MemoryMetaPolicy() {
    }

    /** 服务端管理键集合（调用方需要遍历合并/剥离时用）。 */
    public static Set<String> managedKeys() {
        return MANAGED_META_KEYS;
    }

    /**
     * 客户端 meta 剥离服务端管理字段。
     *
     * @param meta    客户端提交的 meta（可为 null）
     * @param warning 不透明管理键被剥离时的告警出口；传 null 静默
     */
    public static Map<String, Object> stripManaged(Map<String, Object> meta, Consumer<String> warning) {
        Map<String, Object> m = meta == null ? new LinkedHashMap<>() : new LinkedHashMap<>(meta);
        for (String managed : MANAGED_META_KEYS) {
            if (m.remove(managed) != null && OPAQUE_MANAGED_KEYS.contains(managed) && warning != null) {
                warning.accept(managed);
            }
        }
        m.keySet().removeAll(FlowAssetPolicy.managedKeys());
        return m;
    }

    /**
     * 显式提交面 approved=true → activation 高起步 1.0（服务端规则，agent 收尾的预批准写入；
     * 与旧客户端直传 activation:1.0 幂等——两者结果一致）。approved 键本身进 meta 落库：
     * 晋升 scan 门槛豁免读它——衰减只影响排序，不再把预批准条目无声挡在晋升通道外。
     * 不传 / 传 false 不动 activation（沿用合并语义）。
     */
    public static void applyApproval(Map<String, Object> submitted, Map<String, Object> out) {
        if (Boolean.TRUE.equals(submitted == null ? null : submitted.get("approved"))) {
            out.put("approved", true);
            out.put("activation", 1.0);
        }
    }

    /** meta 取值（null 安全）。 */
    public static Object value(Map<String, Object> meta, String key) {
        return meta == null ? null : meta.get(key);
    }

    /** Number → int（非数字 → null）。 */
    public static Integer number(Object o) {
        return o instanceof Number n ? n.intValue() : null;
    }
}
