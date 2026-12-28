package com.meew.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SearchProperties 缺省回落的纯单元测试（无 PG / 无 Spring 上下文——直接构造
 * record 验证 compact constructor 的钳制语义）。ambientTopk=0 是「关」而非
 * 「回落缺省」（bench / 实例需运行时关断恒注入区：服务端单点配置，客户端 topk 不放大）；
 * 负值视为误配回落缺省（与 application.yml 同值）；不得超过 topk-max（否则每个请求
 * 都会被区宽校验拒掉，装配时直接拒）。
 */
class SearchPropertiesTest {

    private static SearchProperties props(int topkMax, int ambientTopk) {
        return new SearchProperties(null, 8, topkMax, ambientTopk, 4,
                0.05, 2, 512, null, null, null, null, null);
    }

    @Test
    void ambientTopkZeroMeansOff() {
        assertThat(props(32, 0).ambientTopk()).isZero(); // 0 = 关：不回落缺省
    }

    @Test
    void ambientTopkNegativeFallsBackToDefault() {
        assertThat(props(32, -1).ambientTopk()).isEqualTo(10); // 误配回落缺省（= application.yml 的缺省值）
    }

    @Test
    void ambientTopkPositiveKept() {
        assertThat(props(32, 3).ambientTopk()).isEqualTo(3); // 正常预算原样保留
    }

    @Test
    void ambientTopkAboveTopkMaxRejected() {
        // 区宽在每次请求里按 topk-max 校验：缺省值超了等于每个请求都被拒，所以装配时直接拒
        assertThatThrownBy(() -> props(8, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ambient-topk (10)")
                .hasMessageContaining("topk-max (8)");
        assertThat(props(10, 10).ambientTopk()).isEqualTo(10); // 等于上限是合法的
    }
}
