package com.meew.service;

import org.junit.jupiter.api.Test;
import org.assertj.core.data.Offset;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 层×类型行为矩阵（行为口径的活文档）：**root 整层 exempt（管理员治理面：不衰减
 * 不遗忘）、project/session 全类型用进废退（τ：project 180d / session 3d；GC
 * horizon ≈ 4.09τ——project 约 2 年、session 约 12 天）**。整表断言 + project/session
 * 衰减曲线对 exp 公式手算核对 + 强化基准前移（用过的少衰减）。机制细节单测在
 * SweepTest；本类按口径整表断言，与其有少量重叠是有意的——矩阵在，口径就在。
 */
public class LayerTypeMatrixTest extends LifecycleHarness {

    private String status(String memId) {
        return (String) rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, memId).get("status");
    }

    @Test
    void matrixUnderApprovedPolicy() {
        // root 两格：整层 exempt——再久不用也不衰减（activation 仍缺省 null）、不 GC
        String rootIs = rec("/root", "lc-mx-root-is", "matrix root is cell", null, null);
        String rootFn = rec("/root", "lc-mx-root-fn", "matrix root fn cell",
                "(define (lc-mx-root-fn x)\n  x)", null);
        // project 两格：全类型参与，τ=180——90 天 ≈ 0.364（远离 GC 线）
        ctx("/lc-mx-p", "/root", "project");
        String projIs = rec("/lc-mx-p", "lc-mx-proj-is", "matrix project is cell", null, null);
        String projFn = rec("/lc-mx-p", "lc-mx-proj-fn", "matrix project fn cell",
                "(define (lc-mx-proj-fn x)\n  x)", null);
        // project GC 可达格：750 天 → 0.6×exp(-750/180) ≈ 0.0093 < 0.01（horizon ≈ 737 天）
        String projIsGc = rec("/lc-mx-p", "lc-mx-proj-gc", "matrix project gc cell", null, null);
        // session 两格：τ=3——30 天远超 horizon → 销毁
        ctx("/lc-mx-s", "/root", "session");
        String sessIs = rec("/lc-mx-s", "lc-mx-sess-is", "matrix session is cell", null, null);
        String sessFn = rec("/lc-mx-s", "lc-mx-sess-fn", "matrix session fn cell",
                "(define (lc-mx-sess-fn x)\n  x)", null);

        for (String id : new String[] {rootIs, rootFn}) {
            backdate(id, 750 * DAY);
        }
        for (String id : new String[] {projIs, projFn}) {
            backdate(id, 90 * DAY);
        }
        backdate(projIsGc, 750 * DAY);
        backdate(sessIs, 30 * DAY);
        backdate(sessFn, 30 * DAY);
        lifecycle.sweep();

        assertThat(itemMeta(rootIs).get("activation")).as("root exempt：is 不衰减").isNull();
        assertThat(itemMeta(rootFn).get("activation")).as("root exempt：defn 不衰减").isNull();
        assertThat(status(rootIs)).as("root 不遗忘（is）").isEqualTo("active");
        assertThat(status(rootFn)).as("root 不遗忘（defn）").isEqualTo("active");
        assertThat(((Number) itemMeta(projIs).get("activation")).doubleValue())
                .as("project is τ=180：90 天 ≈ 0.364").isCloseTo(0.364, Offset.offset(0.02));
        assertThat(((Number) itemMeta(projFn).get("activation")).doubleValue())
                .as("project defn τ=180：90 天 ≈ 0.364（全类型参与）").isCloseTo(0.364, Offset.offset(0.02));
        assertThat(status(projIsGc)).as("project is 跌破阈可 GC（用进废退）").isEqualTo("destroyed");
        assertThat(status(sessIs)).as("session is 衰减触底可 GC").isEqualTo("destroyed");
        assertThat(status(sessFn)).as("session defn 衰减触底可 GC").isEqualTo("destroyed");
    }

    @Test
    void projectDecayCurveMatchesExpFormula() {
        long[] days = {30, 60, 90, 365};
        String[] ids = new String[days.length];
        ctx("/lc-mx-cp", "/root", "project");
        for (int i = 0; i < days.length; i++) {
            ids[i] = rec("/lc-mx-cp", "lc-cv-proj-" + days[i], "curve probe " + days[i], null, null);
            backdate(ids[i], days[i] * DAY);
        }
        lifecycle.sweep();
        for (int i = 0; i < days.length; i++) {
            double expected = 0.6 * Math.exp(-(double) days[i] / 180); // 手算核对公式
            assertThat(((Number) itemMeta(ids[i]).get("activation")).doubleValue())
                    .as("project τ=180，%d 天", days[i])
                    .isCloseTo(expected, Offset.offset(0.02));
        }
        assertThat(status(ids[3])).as("一年不用 ≈ 0.079，仍在 GC 线上").isEqualTo("active");
    }

    @Test
    void sessionDecayCurveStaysAboveGcWithinWeek() {
        ctx("/lc-mx-c", "/root", "session"); // 先建链再写行（recording 对未知 context 400，TestRestTemplate 只回 error body 不抛）
        String d1 = rec("/lc-mx-c", "lc-cv-s-1", "session curve one", null, null);
        String d7 = rec("/lc-mx-c", "lc-cv-s-7", "session curve week", null, null);
        backdate(d1, 1 * DAY);
        backdate(d7, 7 * DAY);
        lifecycle.sweep();
        assertThat(((Number) itemMeta(d1).get("activation")).doubleValue())
                .as("session τ=3，1 天").isCloseTo(0.6 * Math.exp(-1.0 / 3), Offset.offset(0.02));
        assertThat(((Number) itemMeta(d7).get("activation")).doubleValue())
                .as("session τ=3，7 天").isCloseTo(0.6 * Math.exp(-7.0 / 3), Offset.offset(0.02));
        assertThat(status(d1)).isEqualTo("active"); // 0.066 > gc 0.01，一周不用不清
        assertThat(status(d7)).isEqualTo("active");
    }

    @Test
    void reinforcementMovesDecayBaseline() { // 查询命中强化 bump updated_at → 基准前移，用过的少衰减
        ctx("/lc-mx-rb", "/root", "project"); // 参与衰减的层才可观察基准前移（root exempt 不衰减）
        String id = rec("/lc-mx-rb", "lc-rb-proj-is", "baseline shift probe doc", null, null);
        backdate(id, 90 * DAY);
        rest.getForObject("/memories/search?q={q}&context_id={c}", Map.class,
                "baseline shift probe doc", "/lc-mx-rb");
        assertThat(((Number) itemMeta(id).get("activation")).doubleValue())
                .as("search 命中 +0.05（查询档）").isCloseTo(0.65, Offset.offset(1e-9));
        lifecycle.sweep();
        assertThat(((Number) itemMeta(id).get("activation")).doubleValue())
                .as("强化已前移基准：90 天旧账不复合，仍 ≈0.65（未强化则 0.364）")
                .isCloseTo(0.65, Offset.offset(0.01));
    }
}
