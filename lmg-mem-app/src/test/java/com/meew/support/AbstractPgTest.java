package com.meew.support;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base class for integration tests against the dedicated test PG instance.
 * All subclasses share one cached Spring context (Flyway runs once per JVM,
 * against a freshly recreated lmg_mem_test — see {@link TestPg}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "logging.file.name=") // 空值禁文件日志：测试 CWD 落 logs/ 会污染、且与 resident 抢同一滚动文件
public abstract class AbstractPgTest {

  @Autowired
  protected TestRestTemplate rest;

  @DynamicPropertySource
  static void testDatasource(DynamicPropertyRegistry registry) {
    // Side effect first: must run during environment preparation, before Flyway starts.
    TestPg.ensureRunning();
    registry.add("spring.datasource.url", TestPg::jdbcUrl);
    registry.add("spring.datasource.username", () -> TestPg.USER);
    registry.add("spring.datasource.password", () -> TestPg.USER);
    // Worker off: tests assert post-write state synchronously (emb_status='pending'
    // right after recording) and drive IndexingService directly — no scheduler races.
    registry.add("lmg.mem.worker.enabled", () -> "false");
    // Lifecycle sweep off likewise: tests drive LifecycleService.sweep() directly.
    registry.add("lmg.mem.lifecycle.enabled", () -> "false");
    // Verbatim TTL sweep off likewise: tests drive VerbatimService.sweepExpired() directly.
    registry.add("lmg.mem.verbatim.gc-enabled", () -> "false");
    // Verbatim cluster sweep off likewise: background recluster would rewrite row meta
    // behind tests' backs (e.g. recent/meta assertions) and race direct calls — tests
    // drive VerbatimClusterService directly.
    registry.add("lmg.mem.verbatim.cluster-enabled", () -> "false");
    // Verbatim fusion pinned to the legacy max form: this shared context's verbatim search
    // assertions lean on fulltext-perfect rows scoring exactly 1.0 (deterministic gate and
    // ordering despite the stub hash vector's near-random directions — weighted default
    // caps a fulltext-perfect row at ~0.60 when the vector road is absent, and would make
    // those assertions flaky).
    // The weighted default (production form) has its own context in VerbatimFusionTest.
    registry.add("lmg.mem.verbatim.fusion", () -> "max");
    // Auth off for this shared default context: a shell that sourced env.ps1 with a real
    // LMG_MEM_TOKEN in memory/.env (server booted in auth mode) would leak into mvn test
    // and 401 every header-less call. The auth-ON contract lives in TokenAuthFilterTest's
    // own standalone context.
    registry.add("lmg.mem.token", () -> "");
    // Embed 闸门：共享上下文钉死 stub 向量化——本上下文的断言全按 stub 向量语义写
    // （确定性 hash 方向）；source 过 env.ps1 的 shell（真 LMG_MEM_EMBED_* 泄漏自
    // memory/.env）会把装配翻成真 embed、向量序断言连片漂移成假回归。真 provider
    // 装配的检验走各自独立 context（EmbeddingConfigTest 等），不在此上下文。
    registry.add("lmg.mem.embed.provider", () -> "stub");
    registry.add("lmg.mem.embed.required", () -> "false");
  }
}
