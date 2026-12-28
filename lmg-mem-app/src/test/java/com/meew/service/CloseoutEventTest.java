package com.meew.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 收尾事件队列族：入队（project 派生 / 直挂 root 无祖先为 null / 校验 400 /
 * payload 不透明透传往返）、claim（FIFO / 租约内独占 / 租约过期回收重投
 * attempts 累加 / 队空 204）、落定（done / failed 终态 + result 落库；非
 * claimed 态 400——pending 结与重复结都该响）、回放 take（按 project 过滤 /
 * consumed_at 升序 / 一次取尽 / failed 同取 / 非终态不取）。
 * 共享库注意：事件表是全局 FIFO 队列——每测试开头清空本域探针行（/ce- 前缀
 * 隔离），claim 断言才不被他方法遗留行抢序。
 */
public class CloseoutEventTest extends LifecycleHarness {

    @BeforeEach
    void purgeEvents() {
        db.update("DELETE FROM closeout_event WHERE context_id LIKE '/ce-%'");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> enqueue(String ctxId, Map<String, Object> payload) {
        return (Map<String, Object>) rest.postForObject("/lifecycle/closeout-events",
                payload == null ? Map.of("context_id", ctxId)
                        : Map.of("context_id", ctxId, "payload", payload), Map.class);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ResponseEntity<Map> claim(Long leaseMs) {
        String url = "/lifecycle/closeout-events/next" + (leaseMs == null ? "" : "?lease_ms=" + leaseMs);
        return rest.getForEntity(url, Map.class);
    }

    private long enqueueId(String ctxId) {
        return ((Number) enqueue(ctxId, null).get("event_id")).longValue();
    }

    // ---------------------------------------------------------------- 入队

    @Test
    void enqueueDerivesProjectAndRoundTripsPayload() {
        ctx("/ce-proj", "/root", "project");
        ctx("/ce-s1", "/ce-proj", "session");
        Map<String, Object> payload = Map.of(
                "injected", List.of(Map.of("mem_id", "m1", "doc", "d1", "kind", "is")),
                "skillUse", Map.of("fn", Map.of("calls", 2)));
        Map<String, Object> resp = enqueue("/ce-s1", payload);
        assertThat(resp.get("context_id")).isEqualTo("/ce-s1");
        assertThat(resp.get("project_id")).isEqualTo("/ce-proj");
        assertThat(((Number) resp.get("event_id")).longValue()).isPositive();

        ResponseEntity<Map> claimed = claim(null);
        assertThat(claimed.getStatusCode().value()).isEqualTo(200);
        assertThat(((Number) claimed.getBody().get("event_id")).longValue())
                .isEqualTo(((Number) resp.get("event_id")).longValue());
        assertThat((Map<String, Object>) claimed.getBody().get("payload")).isEqualTo(payload); // 不透明透传往返
        assertThat(((Number) claimed.getBody().get("attempts")).intValue()).isEqualTo(1);

        // 直挂 /root 的 session 无 project 祖先 → null（不伪造 root）
        ctx("/ce-s2", "/root", "session");
        assertThat(enqueue("/ce-s2", null).get("project_id")).isNull();
    }

    @Test
    void enqueueRejectsNonSessionUnknownAndMissingContext() {
        ctx("/ce-p", "/root", "project");
        assertThat(rest.postForEntity("/lifecycle/closeout-events", Map.of("context_id", "/ce-p"), Map.class)
                .getStatusCode().value()).isEqualTo(400); // 非 session 层
        assertThat(rest.postForEntity("/lifecycle/closeout-events", Map.of("context_id", "/ce-no-such"), Map.class)
                .getStatusCode().value()).isEqualTo(400); // 未知 ctx
        assertThat(rest.postForEntity("/lifecycle/closeout-events", Map.of(), Map.class)
                .getStatusCode().value()).isEqualTo(400); // 缺 context_id
    }

    // ---------------------------------------------------------------- claim

    @Test
    void claimIsFifoAndExclusiveWithinLease() {
        ctx("/ce-s3", "/root", "session");
        ctx("/ce-s3b", "/root", "session"); // 在飞唯一后同 context 二次入队会幂等命中——FIFO 跨 context 验证
        long e1 = enqueueId("/ce-s3");
        long e2 = enqueueId("/ce-s3b");
        assertThat(((Number) claim(600_000L).getBody().get("event_id")).longValue()).isEqualTo(e1); // FIFO
        assertThat(((Number) claim(600_000L).getBody().get("event_id")).longValue()).isEqualTo(e2);
        assertThat(claim(600_000L).getStatusCode().value()).isEqualTo(204); // 队空；两条都在租约内不重投
        assertThat(claim(600_000L).getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void enqueueDedupsInflightPerContext() {
        ctx("/ce-s6", "/root", "session");
        Map<String, Object> first = enqueue("/ce-s6", Map.of("injected", List.of()));
        // 在飞（pending）二次入队：幂等命中同 event_id，不新建（sweep 每启重扫不积压）
        Map<String, Object> again = enqueue("/ce-s6", Map.of("injected", List.of(Map.of("mem_id", "x"))));
        assertThat(((Number) again.get("event_id")).longValue())
                .isEqualTo(((Number) first.get("event_id")).longValue());
        assertThat(((Number) again.get("created_at")).longValue())
                .isEqualTo(((Number) first.get("created_at")).longValue()); // 命中行原值，非本次 now
        // claim 后仍在飞（claimed 亦受约束）
        assertThat(((Number) claim(null).getBody().get("event_id")).longValue())
                .isEqualTo(((Number) first.get("event_id")).longValue());
        assertThat(((Number) enqueue("/ce-s6", null).get("event_id")).longValue())
                .isEqualTo(((Number) first.get("event_id")).longValue());
        // 落定（终态）后解除约束：下次收尾照常新建
        rest.postForEntity("/lifecycle/closeout-events/" + ((Number) first.get("event_id")).longValue() + "/done",
                Map.of("result", Map.of()), String.class);
        Map<String, Object> fresh = enqueue("/ce-s6", null);
        assertThat(((Number) fresh.get("event_id")).longValue())
                .isNotEqualTo(((Number) first.get("event_id")).longValue());
    }

    @Test
    void expiredLeaseIsReclaimedWithAttemptCount() {
        ctx("/ce-s4", "/root", "session");
        long e = enqueueId("/ce-s4");
        long id = ((Number) claim(600_000L).getBody().get("event_id")).longValue();
        assertThat(id).isEqualTo(e);
        db.update("UPDATE closeout_event SET claimed_at = claimed_at - 60_000 WHERE event_id = ?", e);
        assertThat(claim(600_000L).getStatusCode().value()).isEqualTo(204); // 未过期不回收
        db.update("UPDATE closeout_event SET claimed_at = claimed_at - 7_200_000 WHERE event_id = ?", e);
        ResponseEntity<Map> reclaimed = claim(600_000L);
        assertThat(((Number) reclaimed.getBody().get("event_id")).longValue()).isEqualTo(e); // 过期重投同事件
        assertThat(((Number) reclaimed.getBody().get("attempts")).intValue()).isEqualTo(2); // 次数累加
    }

    // ---------------------------------------------------------------- 分片 claim

    private ResponseEntity<Map> claimShard(int shardIndex, int shardCount) {
        return rest.getForEntity("/lifecycle/closeout-events/next?lease_ms=600000&shard_count=" + shardCount
                + "&shard_index=" + shardIndex, Map.class);
    }

    /** 与服务端同式的片号计算（测试探针用，不重复实现语义——断言只依赖「同输入同片」）。 */
    private int shardOf(String projectId, int n) {
        return db.queryForObject("SELECT ((hashtext(coalesce(?, '')) % ?) + ?) % ?", Integer.class, projectId, n, n, n);
    }

    @Test
    void shardedClaimKeepsProjectSerialAndSkipsOtherShards() {
        int n = 8;
        String pa = "/ce-sh-a";
        String pb = "/ce-sh-b";
        while (shardOf(pa, n) == shardOf(pb, n)) {
            pb = pb + "x"; // 哈希撞片时换名直至异片（本测试要验证的就是片间隔离）
        }
        ctx(pa, "/root", "project");
        ctx(pa + "/s1", pa, "session");
        ctx(pa + "/s2", pa, "session");
        ctx(pb, "/root", "project");
        ctx(pb + "/s1", pb, "session");
        long a1 = enqueueId(pa + "/s1");
        long b1 = enqueueId(pb + "/s1");
        long a2 = enqueueId(pa + "/s2"); // 全局序 a1 → b1 → a2
        int iA = shardOf(pa, n);
        int iB = shardOf(pb, n);
        assertThat(iA).isNotEqualTo(iB);
        // 本片 FIFO：先领 a1
        assertThat(((Number) claimShard(iA, n).getBody().get("event_id")).longValue()).isEqualTo(a1);
        // 同 project 恒同片：b1 全局序更早但在异片，本片直接领到 a2——A 用户两发串行在一片
        assertThat(((Number) claimShard(iA, n).getBody().get("event_id")).longValue()).isEqualTo(a2);
        // B 片独立领到 b1；A 片再领 = 空
        assertThat(((Number) claimShard(iB, n).getBody().get("event_id")).longValue()).isEqualTo(b1);
        assertThat(claimShard(iA, n).getStatusCode().value()).isEqualTo(204);
        assertThat(claimShard(iB, n).getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void shardedClaimDegradesToGlobalFifoAtCountOne() {
        ctx("/ce-sh1-a", "/root", "session");
        ctx("/ce-sh1-b", "/root", "session");
        long e1 = enqueueId("/ce-sh1-a");
        long e2 = enqueueId("/ce-sh1-b");
        // n=1 退化 = 全局 FIFO（兼容面：单 worker 传 0/1 与不传分片等价）
        assertThat(((Number) claimShard(0, 1).getBody().get("event_id")).longValue()).isEqualTo(e1);
        assertThat(((Number) claimShard(0, 1).getBody().get("event_id")).longValue()).isEqualTo(e2);
        assertThat(claimShard(0, 1).getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void nullProjectRowsLandInDeterministicShard() {
        ctx("/ce-sh-np", "/root", "session"); // 直挂 root：project 派生为 null
        long e = enqueueId("/ce-sh-np");
        int iNull = shardOf("", 8); // coalesce 空串哈希——null 行以空串落片，归属确定
        assertThat(((Number) claimShard(iNull, 8).getBody().get("event_id")).longValue()).isEqualTo(e);
        assertThat(claimShard(iNull, 8).getStatusCode().value()).isEqualTo(204); // 本片取尽
    }

    @Test
    void shardParamsValidate() {
        // 两参必须同传
        assertThat(rest.getForEntity("/lifecycle/closeout-events/next?shard_count=4", Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.getForEntity("/lifecycle/closeout-events/next?shard_index=0", Map.class)
                .getStatusCode().value()).isEqualTo(400);
        // 片号越界 / 片数越界
        assertThat(rest.getForEntity("/lifecycle/closeout-events/next?shard_count=4&shard_index=4", Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.getForEntity("/lifecycle/closeout-events/next?shard_count=4&shard_index=-1", Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.getForEntity("/lifecycle/closeout-events/next?shard_count=0&shard_index=0", Map.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(rest.getForEntity("/lifecycle/closeout-events/next?shard_count=1025&shard_index=0", Map.class)
                .getStatusCode().value()).isEqualTo(400);
    }

    // ---------------------------------------------------------------- 落定

    @Test
    void doneRequiresClaimedStateAndIsTerminal() {
        ctx("/ce-s5", "/root", "session");
        long e = enqueueId("/ce-s5");
        // pending 落定 = 未消费先结（worker bug）→ 400
        assertThat(rest.postForEntity("/lifecycle/closeout-events/" + e + "/done",
                Map.of("result", Map.of("promoted", 1)), String.class)
                .getStatusCode().value()).isEqualTo(400);
        assertThat(((Number) claim(null).getBody().get("event_id")).longValue()).isEqualTo(e);
        assertThat(rest.postForEntity("/lifecycle/closeout-events/" + e + "/done",
                Map.of("result", Map.of("promoted", 2, "reviewed", 1)), String.class)
                .getStatusCode().value()).isEqualTo(200);
        Map<String, Object> row = db.queryForMap(
                "SELECT status, consumed_at, result::text AS result_json FROM closeout_event WHERE event_id = ?", e);
        assertThat(row.get("status")).isEqualTo("done");
        assertThat(((Number) row.get("consumed_at")).longValue()).isPositive();
        assertThat((String) row.get("result_json")).contains("\"promoted\"").contains("\"reviewed\""); // PG jsonb ::text 输出带空格，不钉精确格式
        // 重复落定 = 双消费信号 → 400
        assertThat(rest.postForEntity("/lifecycle/closeout-events/" + e + "/done",
                Map.of("result", Map.of()), String.class).getStatusCode().value()).isEqualTo(400);

        // failed 终态（消费端异常，result 携错误摘要）
        long e2 = enqueueId("/ce-s5");
        claim(null);
        assertThat(rest.postForEntity("/lifecycle/closeout-events/" + e2 + "/done",
                Map.of("failed", true, "result", Map.of("error", "llm unavailable")), String.class)
                .getStatusCode().value()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT status FROM closeout_event WHERE event_id = ?", String.class, e2))
                .isEqualTo("failed");
    }

    // ---------------------------------------------------------------- 回放 take

    @Test
    void lastResultTakesOncePerProjectInConsumedOrder() {
        ctx("/ce-pa", "/root", "project");
        ctx("/ce-sa1", "/ce-pa", "session");
        ctx("/ce-sa2", "/ce-pa", "session");
        ctx("/ce-pb", "/root", "project");
        ctx("/ce-sb1", "/ce-pb", "session");
        long eA1 = enqueueId("/ce-sa1");
        long eB = enqueueId("/ce-sb1");
        long eA2 = enqueueId("/ce-sa2");
        ctx("/ce-sa3", "/ce-pa", "session");
        enqueueId("/ce-sa3"); // 未领——非终态不进回放（在飞唯一约束下另起 context 验证）
        // 消费顺序 eA1 → eB → eA2（eA2 failed）
        claim(null); // eA1
        rest.postForEntity("/lifecycle/closeout-events/" + eA1 + "/done",
                Map.of("result", Map.of("promoted", 1)), String.class);
        claim(null); // eB
        rest.postForEntity("/lifecycle/closeout-events/" + eB + "/done",
                Map.of("result", Map.of("promoted", 0)), String.class);
        claim(null); // eA2
        rest.postForEntity("/lifecycle/closeout-events/" + eA2 + "/done",
                Map.of("failed", true, "result", Map.of("error", "x")), String.class);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pa = (List<Map<String, Object>>) (List<?>) rest
                .getForObject("/lifecycle/closeout-events/last-result?project=/ce-pa", List.class);
        assertThat(pa.stream().map(r -> ((Number) r.get("event_id")).longValue()))
                .containsExactly(eA1, eA2); // consumed 升序；failed 同取
        assertThat(pa.get(1).get("status")).isEqualTo("failed");
        // 一次取尽（take 语义）：再取空
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> again = (List<Map<String, Object>>) (List<?>) rest
                .getForObject("/lifecycle/closeout-events/last-result?project=/ce-pa", List.class);
        assertThat(again).isEmpty();
        // project 过滤：pb 的 eB 独立取走
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pb = (List<Map<String, Object>>) (List<?>) rest
                .getForObject("/lifecycle/closeout-events/last-result?project=/ce-pb", List.class);
        assertThat(pb.stream().map(r -> ((Number) r.get("event_id")).longValue())).containsExactly(eB);
        // 不过滤面（admin）：此刻全取尽 → 空；ePending 非终态始终不进
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> all = (List<Map<String, Object>>) (List<?>) rest
                .getForObject("/lifecycle/closeout-events/last-result", List.class);
        assertThat(all).isEmpty();
    }
}
