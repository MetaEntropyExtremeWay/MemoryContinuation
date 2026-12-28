package com.meew.controller;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Health acceptance: actuator health reflects app + database. */
public class HealthEndpointTest extends AbstractPgTest {

  @Test
  @SuppressWarnings("unchecked")
  void healthIsUpIncludingDb() {
    Map<String, Object> body = rest.getForObject("/actuator/health", Map.class);
    assertThat(body.get("status")).isEqualTo("UP");

    Map<String, Object> components = (Map<String, Object>) body.get("components");
    assertThat(components).containsKey("db");
    Map<String, Object> db = (Map<String, Object>) components.get("db");
    assertThat(db.get("status")).isEqualTo("UP");
  }

  @Test
  @SuppressWarnings("unchecked")
  void outboxComponentExposesBacklog() { // 积压/死信量面（数据级告警，状态恒 UP）
    Map<String, Object> body = rest.getForObject("/actuator/health", Map.class);
    Map<String, Object> components = (Map<String, Object>) body.get("components");
    assertThat(components).containsKey("outbox");
    Map<String, Object> outbox = (Map<String, Object>) components.get("outbox");
    assertThat(outbox.get("status")).isEqualTo("UP");
    Map<String, Object> details = (Map<String, Object>) outbox.get("details");
    assertThat(details).containsKeys("pending", "dead");
    assertThat(((Number) details.get("pending")).longValue()).isGreaterThanOrEqualTo(0);
  }
}
