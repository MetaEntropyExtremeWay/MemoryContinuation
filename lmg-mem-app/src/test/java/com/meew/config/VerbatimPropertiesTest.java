package com.meew.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * verbatim 域配置纯单测（不起 Spring）：融合三键与聚团键的缺省值 + fail-fast
 * 域校验（fusion 枚举、权重 [0,1]、聚团四参正整数域——配置 typo 启动即拦，
 * 不静默跑错形态）。聚团缺省 = 上游原参 = 对拍基线，断言钉死防漂移。
 * 两态分派的端到端面在 VerbatimFusionTest（weighted 缺省）与共享基座
 * （AbstractPgTest 钉 max + 聚团调度关）。
 */
class VerbatimPropertiesTest {

    @Test
    void defaultsAreWeightedFusionWithFulltextLeadingWeights() {
        VerbatimProperties p = new VerbatimProperties(
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertThat(p.fusion()).isEqualTo("weighted");
        assertThat(p.vectorWeight().doubleValue()).isEqualTo(0.40);
        assertThat(p.fulltextWeight().doubleValue()).isEqualTo(0.60);
        // 既有键缺省不随新键加入而漂移
        assertThat(p.scope()).isEqualTo("auto");
        assertThat(p.scopeLock()).isFalse();
        assertThat(p.gcEnabled()).isTrue();
        assertThat(p.ttlMs()).isEqualTo(2_592_000_000L);
    }

    @Test
    void clusterDefaultsMatchUpstreamParams() {
        VerbatimProperties p = new VerbatimProperties(
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertThat(p.clusterEnabled()).isTrue();
        assertThat(p.clusterIntervalMs()).isEqualTo(30_000L);
        assertThat(p.clusterInitialDelayMs()).isEqualTo(60_000L);
        assertThat(p.cluster()).isEqualTo(new VerbatimProperties.Cluster(7, 7, 49, 1));
    }

    @Test
    void clusterParamsFillPartiallyAndValidateDomain() {
        // 部分配置：未给键回落上游缺省
        VerbatimProperties p = new VerbatimProperties(
                null, null, null, null, null, null, null, null, null,
                null, null, null, new VerbatimProperties.Cluster(null, 9, null, null));
        assertThat(p.cluster()).isEqualTo(new VerbatimProperties.Cluster(7, 9, 49, 1));
        // 域校验：k / maxSize / lookback ≥ 1、minChars ≥ 0，越界启动即拒
        assertThatThrownBy(() -> new VerbatimProperties.Cluster(0, 7, 49, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lmg.mem.verbatim.cluster");
        assertThatThrownBy(() -> new VerbatimProperties.Cluster(7, 0, 49, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lmg.mem.verbatim.cluster");
        assertThatThrownBy(() -> new VerbatimProperties.Cluster(7, 7, 0, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lmg.mem.verbatim.cluster");
        assertThatThrownBy(() -> new VerbatimProperties.Cluster(7, 7, 49, -1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lmg.mem.verbatim.cluster");
    }

    @Test
    void rejectsUnknownFusion() {
        assertThatThrownBy(() -> new VerbatimProperties(
                null, null, null, null, null, null, "mixed", 0.5, 0.5, null, null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lmg.mem.verbatim.fusion");
    }

    @Test
    void rejectsWeightsOutsideUnitInterval() {
        assertThatThrownBy(() -> new VerbatimProperties(
                null, null, null, null, null, null, "weighted", 1.2, 0.15, null, null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[0,1]");
        assertThatThrownBy(() -> new VerbatimProperties(
                null, null, null, null, null, null, "weighted", 0.6, -0.1, null, null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[0,1]");
    }

    @Test
    void acceptsMaxFusionWithBoundaryWeights() {
        // max 形态不消费权重，但域校验照做——边界值 0/1 合法（回拨 + 退化形态可配）
        VerbatimProperties p = new VerbatimProperties(
                null, null, null, null, null, null, "max", 0.0, 1.0, null, null, null, null);
        assertThat(p.fusion()).isEqualTo("max");
        assertThat(p.vectorWeight().doubleValue()).isEqualTo(0.0);
        assertThat(p.fulltextWeight().doubleValue()).isEqualTo(1.0);
    }
}
