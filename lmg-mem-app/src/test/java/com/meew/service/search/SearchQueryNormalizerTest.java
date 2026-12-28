package com.meew.service.search;

import com.meew.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 检索查询纯函数：query/kind 校验、CJK bigram、拉丁切段、trgm 源判定。 */
class SearchQueryNormalizerTest {

    @Test
    void normalizeQueriesTrimsAndKeepsOrder() {
        assertThat(SearchQueryNormalizer.normalizeQueries(List.of(" a ", "b"))).containsExactly("a", "b");
        assertThatThrownBy(() -> SearchQueryNormalizer.normalizeQueries(null))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SearchQueryNormalizer.normalizeQueries(List.of(" ")))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> SearchQueryNormalizer.normalizeQueries(
                List.of("1", "2", "3", "4", "5", "6", "7", "8", "9")))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void normalizeKindAllowsKnownAndRejectsUnknown() {
        assertThat(SearchQueryNormalizer.normalizeKind(null)).isNull();
        assertThat(SearchQueryNormalizer.normalizeKind(" ")).isNull();
        assertThat(SearchQueryNormalizer.normalizeKind("defn")).isEqualTo("defn");
        assertThatThrownBy(() -> SearchQueryNormalizer.normalizeKind("bad"))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void expandQueryTermsKeepsCjkBigramsAndLatinTokens() {
        assertThat(SearchQueryNormalizer.expandQueryTerms("摄氏转华氏 函数")).isEqualTo("摄氏 氏转 转华 华氏 函数");
        assertThat(SearchQueryNormalizer.expandQueryTerms("celsius->fahrenheit")).isEqualTo("celsius fahrenheit");
        assertThat(SearchQueryNormalizer.expandQueryTerms("摄氏celsius")).isEqualTo("摄氏 celsius");
        assertThat(SearchQueryNormalizer.expandQueryTerms("好")).isEqualTo("好");
        assertThat(SearchQueryNormalizer.expandQueryTerms("  ")).isEmpty();
    }

    @Test
    void hasTrgmSourceOnlyAsciiAlnum() {
        assertThat(SearchQueryNormalizer.hasTrgmSource("celsius 2")).isTrue();
        assertThat(SearchQueryNormalizer.hasTrgmSource("摄氏转华氏")).isFalse();
        assertThat(SearchQueryNormalizer.hasTrgmSource(null)).isFalse();
    }
}
