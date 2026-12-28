package com.meew.repository;

import com.meew.support.AbstractPgTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Schema acceptance: migration, tables, halfvec index, root seed. */
public class SchemaMigrationTest extends AbstractPgTest {

  @Autowired
  private JdbcTemplate jdbc;

  @Test
  void flywayAppliedAllMigrationsSuccessfully() {
    List<Map<String, Object>> rows =
        jdbc.queryForList("SELECT version, success FROM flyway_schema_history ORDER BY installed_rank");
    assertThat(rows).extracting(r -> String.valueOf(r.get("version")))
        .containsExactly("1"); // 单一基线（后续迁移从 V2 起递增）
    assertThat(rows).allSatisfy(r -> assertThat(r.get("success")).isEqualTo(true));
  }

  /** 预计算列：插入与 meta 更新都由触发器重算——词项变更即刻反映。 */
  @Test
  void searchTextMaintainedByTrigger() throws java.sql.SQLException {
    jdbc.update("""
        INSERT INTO memories (mem_id, context_id, kind, name, doc, meta, created_at, updated_at)
        VALUES ('t-st-trg', '/root', 'is', 'Trg Probe', 'Trigger Doc', '{"keywords":["kwA"]}', 0, 0)
        """);
    assertThat(jdbc.queryForObject(
        "SELECT search_text FROM memories WHERE mem_id = 't-st-trg'", String.class))
        .isEqualTo("trg probe trigger doc kwa");
    // 词项数组：ASCII token 整词 + CJK 单字与 bigram；头部 = 前缀截断
    var terms = jdbc.queryForObject(
        "SELECT search_terms FROM memories WHERE mem_id = 't-st-trg'", java.sql.Array.class);
    assertThat((String[]) terms.getArray())
        .containsExactlyInAnyOrder("trg", "probe", "trigger", "doc", "kwa");
    assertThat(jdbc.queryForObject(
        "SELECT search_head FROM memories WHERE mem_id = 't-st-trg'", String.class))
        .isEqualTo("trg probe trigger doc kwa");
    jdbc.update("UPDATE memories SET meta = '{\"keywords\":[\"kwB\"]}'::jsonb WHERE mem_id = 't-st-trg'");
    assertThat(jdbc.queryForObject(
        "SELECT search_text FROM memories WHERE mem_id = 't-st-trg'", String.class))
        .isEqualTo("trg probe trigger doc kwb");

    // 无名行：NULL 传播（search_text/head 为 NULL、词项为空数组）——全文路恒不命中的既有语义
    jdbc.update("""
        INSERT INTO memories (mem_id, context_id, kind, name, doc, meta, created_at, updated_at)
        VALUES ('t-st-null', '/root', 'is', NULL, '摄氏转华氏', '{}', 0, 0)
        """);
    assertThat(jdbc.queryForObject(
        "SELECT search_text IS NULL AND search_head IS NULL FROM memories WHERE mem_id = 't-st-null'",
        Boolean.class)).isTrue();
    assertThat((String[]) jdbc.queryForObject(
        "SELECT search_terms FROM memories WHERE mem_id = 't-st-null'", java.sql.Array.class).getArray())
        .isEmpty();

    // CJK 行：单字 + 相邻 bigram 都要进数组（与检索侧 expandQueryTerms 同口径）
    jdbc.update("""
        INSERT INTO memories (mem_id, context_id, kind, name, doc, meta, created_at, updated_at)
        VALUES ('t-st-zh', '/root', 'is', 'zh', '摄氏转华氏', '{}', 0, 0)
        """);
    var zh = jdbc.queryForObject(
        "SELECT search_terms FROM memories WHERE mem_id = 't-st-zh'", java.sql.Array.class);
    assertThat((String[]) zh.getArray()).containsExactlyInAnyOrder(
        "zh", "摄", "氏", "转", "华", "摄氏", "氏转", "转华", "华氏");
  }

  @Test
  void coreTablesExist() {
    for (String table : new String[] { "contexts", "memories", "outbox_event", "memories_vec",
                                       "audit_log", "review_queue", "session_eval",
                                       "memories_verbatim", "verbatim_outbox", "verbatim_vec" }) {
      Integer n = jdbc.queryForObject(
          "SELECT count(*) FROM pg_tables WHERE tablename = ?", Integer.class, table);
      assertThat(n).as("table %s", table).isEqualTo(1);
    }
  }

  @Test
  void halfvecHnswIndexInPlace() {
    String def = jdbc.queryForObject(
        "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_mem_vec_hnsw'", String.class);
    // Direct HNSW caps at 2000 dims; the index must be the halfvec expression form
    // (search SQL must use the same expression for distance).
    assertThat(def).contains("halfvec(2560)").contains("hnsw");
    // 原文层向量索引同形态（verbatim_vec）
    String vbDef = jdbc.queryForObject(
        "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_vb_vec_hnsw'", String.class);
    assertThat(vbDef).contains("halfvec(2560)").contains("hnsw");
  }

  @Test
  void rootContextSeeded() {
    String layer = jdbc.queryForObject(
        "SELECT layer FROM contexts WHERE context_id = '/root'", String.class);
    assertThat(layer).isEqualTo("root");
  }
}
