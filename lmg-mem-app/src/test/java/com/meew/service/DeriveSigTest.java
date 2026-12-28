package com.meew.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * deriveSig（defn value → 调用签名串）纯静态单测：注入面 funcall 参数名靠它免猜。
 * 与 agent 客户端 parseSkillSig 同格式（「名(形参1, 形参2)」/ 无参裸名）。
 */
class DeriveSigTest {

    @Test
    void deriveFromDefineWithParams() {
        assertThat(SearchService.deriveSig("defn", "(define (dir-file-inventory root-str)\n  (define root (string->path root-str))\n  root)"))
                .isEqualTo("dir-file-inventory(root-str)");
        assertThat(SearchService.deriveSig("defn", "(define (f a b c) 1)")).isEqualTo("f(a, b, c)");
    }

    @Test
    void noParamsBareName() {
        assertThat(SearchService.deriveSig("defn", "(define (now) 1)")).isEqualTo("now");
    }

    @Test
    void nonDefnOrMalformedNull() {
        assertThat(SearchService.deriveSig("is", "(define (x a) 1)")).isNull(); // 事实不带签名
        assertThat(SearchService.deriveSig("defn", null)).isNull();
        assertThat(SearchService.deriveSig("defn", "not a define")).isNull(); // 非 define 形态（老脏行）
    }
}
