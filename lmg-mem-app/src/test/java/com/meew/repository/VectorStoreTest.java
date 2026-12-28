package com.meew.repository;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Vector acceptance: pgvector is live in the delivery-relevant configuration —
 * 2560-dim storage, halfvec expression distance (same expression as the HNSW index),
 * and FK cascade from memories to memories_vec.
 */
public class VectorStoreTest extends AbstractPgTest {

  @Autowired
  private JdbcTemplate jdbc;

  @Test
  void vectorRoundTripAndCascadeDelete() {
    jdbc.update("""
        INSERT INTO memories (mem_id, context_id, kind, name, doc, value, meta, created_at, updated_at)
        VALUES ('vec-test-1', '/root', 'is', NULL, 'vector round trip', '', '{}', 0, 0)
        """);
    jdbc.update("""
        INSERT INTO memories_vec
        SELECT 'vec-test-1', ('[' || array_to_string(array_agg(0.1), ',') || ']')::vector
        FROM generate_series(1, 2560)
        """);

    Integer dims = jdbc.queryForObject(
        "SELECT vector_dims(embedding) FROM memories_vec WHERE mem_id = 'vec-test-1'",
        Integer.class);
    assertThat(dims).isEqualTo(2560);

    Double selfDistance = jdbc.queryForObject("""
        SELECT (embedding::halfvec(2560) <=> embedding::halfvec(2560))::float8
        FROM memories_vec WHERE mem_id = 'vec-test-1'
        """, Double.class);
    assertThat(selfDistance).isCloseTo(0.0, within(1e-6));

    jdbc.update("DELETE FROM memories WHERE mem_id = 'vec-test-1'");
    Integer left = jdbc.queryForObject(
        "SELECT count(*) FROM memories_vec WHERE mem_id = 'vec-test-1'", Integer.class);
    assertThat(left).isZero();
  }
}
