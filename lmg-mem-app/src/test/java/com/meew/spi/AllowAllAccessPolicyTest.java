package com.meew.spi;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** 全放行策略：三方法对任意入参（含 null / 空白）不裁决、visibleContexts 空集 = 不收窄。 */
public class AllowAllAccessPolicyTest {

    @Test
    void neverDenies() {
        AllowAllAccessPolicy p = new AllowAllAccessPolicy();
        assertThatCode(() -> {
            p.checkRead("/root");
            p.checkWrite("/root/main");
            p.checkRead(null);
            p.checkWrite(" ");
        }).doesNotThrowAnyException();
        assertThat(p.visibleContexts()).isEmpty();
    }

    @Test
    void ifPresentGuardsSkipMalformed() {
        AllowAllAccessPolicy p = new AllowAllAccessPolicy();
        // 空值护栏：null / 空白不进裁决（成形与否交域校验），自然也不会抛
        assertThatCode(() -> {
            p.checkReadIfPresent(null);
            p.checkReadIfPresent("");
            p.checkReadIfPresent("  ");
            p.checkWriteIfPresent(null);
        }).doesNotThrowAnyException();
    }
}
