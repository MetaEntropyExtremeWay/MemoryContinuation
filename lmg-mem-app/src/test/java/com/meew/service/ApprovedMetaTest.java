package com.meew.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * meta.approved 显式提交面（服务端规则）：approved=true → activation 高起步 1.0，
 * 晋升 scan 门槛豁免。行为锚点：新建 / upsert 两分支的高起步与幂等、未提交键保留
 * （approved 旧值不丢）、false 不触发、衰减后豁免仍在（批准语义不因时间流逝失效）、
 * activation / promoted_from 透传剥离（服务端管理面，唯一激活度提交口是 approved）。
 */
public class ApprovedMetaTest extends LifecycleHarness {

    /** 读回 activation：物理键缺省 = 0.6（读侧 COALESCE 虚拟缺省——未被 applyApproval / reinforce / decay 触碰）。 */
    private double activation(String memId) {
        Object v = itemMeta(memId).get("activation");
        return v == null ? 0.6 : ((Number) v).doubleValue();
    }

    @Test
    void approvedOnInsertSetsHighActivation() {
        String c = "/s2-apr-i";
        ctx(c, "/root", "session");
        String id = rec(c, "s2-apr-new", "预批准新建探针", null, Map.of("approved", true));
        assertThat(activation(id)).isEqualTo(1.0);
        assertThat(itemMeta(id).get("approved")).isEqualTo(true);
    }

    @Test
    void approvedOnUpsertIsIdempotent() {
        String c = "/s2-apr-u";
        ctx(c, "/root", "session");
        // 普通写入（缺省 0.6）→ 带 approved upsert → 高起步；重复提交幂等
        String id = rec(c, "s2-apr-up", "幂等探针", null, null);
        assertThat(activation(id)).isEqualTo(0.6);
        rec(c, "s2-apr-up", "幂等探针 v2", null, Map.of("approved", true));
        assertThat(activation(id)).isEqualTo(1.0);
        rec(c, "s2-apr-up", "幂等探针 v3", null, Map.of("approved", true));
        assertThat(activation(id)).isEqualTo(1.0);
        assertThat(itemMeta(id).get("approved")).isEqualTo(true);
    }

    @Test
    void unsubmittedApprovalSurvivesMerge() {
        String c = "/s2-apr-m";
        ctx(c, "/root", "session");
        String id = rec(c, "s2-apr-keep", "合并保留探针", null, Map.of("approved", true));
        rec(c, "s2-apr-keep", "合并保留探针 v2", null, null); // upsert 不带 approved
        Map<String, Object> meta = itemMeta(id);
        assertThat(meta.get("approved")).isEqualTo(true); // 未提交键保留（合并语义）——豁免仍生效
        assertThat(activation(id)).isEqualTo(0.6); // 激活度是服务端管理面：随 revision 剥离重置（豁免读 approved 不看它）
    }

    @Test
    void approvedFalseDoesNotTrigger() {
        String c = "/s2-apr-f";
        ctx(c, "/root", "session");
        String id = rec(c, "s2-apr-false", "false 不触发探针", null, Map.of("approved", false));
        Map<String, Object> meta = itemMeta(id);
        assertThat(meta.get("approved")).isEqualTo(false); // 普通键直通落库
        assertThat(activation(id)).isEqualTo(0.6); // 不高起步
    }

    @Test
    void scanExemptsApprovedAfterDecay() {
        String c = "/s2-apr-scan";
        ctx(c, "/root", "session");
        String approved = rec(c, "s2-apr-scan-a", "豁免晋升探针", null, Map.of("approved", true));
        String plain = rec(c, "s2-apr-scan-p", "对照普通探针", null, null);
        // 衰减 tick 把两行都拉到阈值下（session 晋升线 0.7）
        db.update("UPDATE memories SET meta = jsonb_set(meta, '{activation}', to_jsonb(0.51::float8)) "
                + "WHERE mem_id IN (?, ?)", approved, plain);

        LifecycleService.PromotionScanResult r = lifecycle.promotionScan(c);
        List<String> ids = r.candidates().stream().map(LifecycleService.PromotionCandidate::memId).toList();
        assertThat(ids).contains(approved); // 批准豁免：衰减不把预批准条目挡在晋升通道外
        assertThat(ids).doesNotContain(plain); // 对照：无批准的行照常受门槛
    }

    @Test
    void activationPassthroughIsStripped() { // 激活度唯一合法提交面是 approved（透传剥离 + warn 留痕）
        String c = "/s2-apr-x1";
        ctx(c, "/root", "session");
        String id = rec(c, "s2-apr-act", "激活度透传剥离探针", null, Map.of("activation", 0.99));
        assertThat(itemMeta(id)).doesNotContainKey("activation"); // 不落物理键（读侧缺省 0.6）
    }

    @Test
    void promotedFromPassthroughIsStripped() { // 溯源只由晋升克隆写入
        String c = "/s2-apr-x2";
        ctx(c, "/root", "session");
        String id = rec(c, "s2-apr-pf", "溯源透传剥离探针", null, Map.of("promoted_from", "fake-source-id"));
        assertThat(itemMeta(id)).doesNotContainKey("promoted_from");
    }
}
