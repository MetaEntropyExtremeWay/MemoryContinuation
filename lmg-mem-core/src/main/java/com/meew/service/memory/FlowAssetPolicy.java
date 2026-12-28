package com.meew.service.memory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * flow 资产写面策略：服务端管理的 meta 键、input 槽位提取与签名哈希。
 *
 * 这些是 flow 资产的服务端规则，不属于通用 is/defn/funcall 写入；抽成纯策略后
 * MemoryService 只负责编排与持久化。
 */
public final class FlowAssetPolicy {

    /** flow 资产的服务端管理 meta 键：写面剥离；生命周期计数由埋点与运营端点维护，
     *  签名与槽位由写面计算——客户端提交一律不可信。 */
    private static final Set<String> MANAGED_KEYS =
            Set.of("flow_status", "success_streak", "fallback_count", "mis_hit_count",
                    "last_verified_at", "signature_hash", "slots");

    /** 流程级输入槽词法提取（`input.名` 前缀标识符）——词法扫非 DSL 语义解析。 */
    private static final Pattern INPUT_SLOT = Pattern.compile("\\binput\\.([A-Za-z0-9_-]+)");

    private FlowAssetPolicy() {
    }

    /** 客户端不可提交的 flow 管理键（写面剥离）。 */
    public static Set<String> managedKeys() {
        return MANAGED_KEYS;
    }

    /** flow 写面资产字段：生命周期计数初始值 + 服务端计算的槽位与签名。 */
    public static void applyInitialFields(Map<String, Object> m, String name, String value, String doc, long now) {
        List<String> slots = extractInputSlots(value);
        m.put("slots", slots);
        m.put("signature_hash", signature(name, slots, doc));
        m.put("flow_status", "candidate");
        m.put("success_streak", 0);
        m.put("fallback_count", 0);
        m.put("mis_hit_count", 0);
        m.put("last_verified_at", now);
    }

    /** `input.名` 槽位提取：去重保序（首现序）——参数化 DSL 的槽即资产参数。 */
    public static List<String> extractInputSlots(String value) {
        LinkedHashSet<String> slots = new LinkedHashSet<>();
        if (value != null) {
            Matcher m = INPUT_SLOT.matcher(value);
            while (m.find()) {
                slots.add(m.group(1));
            }
        }
        return List.copyOf(slots);
    }

    /** 资产签名 = SHA-256(name + 槽位逗号序连 + doc) 前 16 hex：同名 upsert 漂移检测与
     *  注入面签名核对共用（doc 微调也漂移——doc 是目录行主旨，改动本就该重验）。 */
    public static String signature(String name, List<String> slots, String doc) {
        String input = name + "\n" + String.join(",", slots) + "\n" + (doc == null ? "" : doc);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
