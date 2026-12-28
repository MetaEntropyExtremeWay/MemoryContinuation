package com.meew.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.exception.BadRequestException;
import com.meew.repository.CloseoutEventRepository;
import com.meew.repository.ContextRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 收尾事件队列域：会话收尾异步化的服务端半边。退出侧（exo）只入队一发即走；
 * 常驻 worker（daemon）claim + 租约消费、done 落定；下会话启动回放取走
 * （take 语义——取走即落 delivered_at，一次一回放）。
 *
 * <ul>
 *   <li><b>入队</b>（{@link #enqueue}）：context 须存在且 session 层（与
 *       promotion-scan 同口径——事件就是会话收尾）；project_id 服务端派生
 *       （最近 project 祖先），客户端不传——单一真相，免各端爬树口径漂移。
 *       payload 对服务端不透明（客户端态快照，消费端契约）。</li>
 *   <li><b>claim</b>（{@link #claim}）：FIFO 领走 pending 或租约过期的 claimed
 *       （回收重投 attempts+1）；租约时长请求参数（1ms–1h，缺省 10 分钟——
 *       评估链是真 LLM 分钟级）。双状态对账：事件 done 只记录消费结果，
 *       「会话已评估」的真相仍在 session_eval（worker 跑完晋升流打标）。</li>
 *   <li><b>落定</b>（{@link #markDone}）：仅 claimed 态可落定（done / failed），
 *       状态不符 400——pending 落定 = 未消费先结（worker bug），重复落定 =
 *       双消费信号，都该响不该吞。</li>
 *   <li><b>回放</b>（{@link #takeResults}）：未回放的终态行（done / failed 同取
 *       ——失败也要如实播报）按 consumed_at 升序取走；project 过滤可选。</li>
 * </ul>
 */
@Service
public class CloseoutEventService {

    private static final Logger log = LoggerFactory.getLogger(CloseoutEventService.class);

    private static final TypeReference<Map<String, Object>> JSON_TYPE = new TypeReference<>() {};

    /** 缺省租约 10 分钟：评估链是真 LLM 分钟级；上限 1 小时（防手滑传天文数字把事件焊死在 claimed）。 */
    static final long DEFAULT_LEASE_MS = 600_000L;
    static final long MAX_LEASE_MS = 3_600_000L;

    /** 分片数上限：防手滑天文数字（千路消费已远超任何现实部署；消费端池化上限另在客户端约束）。 */
    static final int MAX_SHARD_COUNT = 1024;

    /** 入队结果（event_id 即回执——退出侧一发即走的全部应答面）。 */
    public record Enqueued(long eventId, String contextId, String projectId, long createdAt) {}

    /** claim 结果：payload 已还原为对象（消费端注入评估用）。 */
    public record Claimed(long eventId, String contextId, String projectId, Map<String, Object> payload,
                          int attempts, long claimedAt, long createdAt) {}

    /** 回放行：failed 也取（result 携错误摘要——失败如实播报）。 */
    public record ResultItem(long eventId, String contextId, String projectId, String status,
                             Map<String, Object> result, long consumedAt, long createdAt) {}

    private final CloseoutEventRepository events;
    private final ContextRepository contexts;
    private final ObjectMapper json;

    public CloseoutEventService(CloseoutEventRepository events, ContextRepository contexts, ObjectMapper json) {
        this.events = events;
        this.contexts = contexts;
        this.json = json;
    }

    public Enqueued enqueue(String contextId, Map<String, Object> payload) {
        requireSessionContext(contextId);
        String projectId = events.deriveProjectId(contextId);
        CloseoutEventRepository.EnqueueResult r = events.enqueue(contextId, projectId,
                toJson(payload == null ? Map.of() : payload), System.currentTimeMillis());
        if (r.dedup()) {
            // 幂等命中（在飞部分唯一索引）：sweep 每启重扫 / 退出侧重入队不积压重复事件
            log.info("closeout-event enqueue dedup-hit id={} context={} project={}", r.eventId(), contextId, projectId);
        } else {
            log.info("closeout-event enqueued id={} context={} project={}", r.eventId(), contextId, projectId);
        }
        return new Enqueued(r.eventId(), contextId, projectId, r.createdAt());
    }

    /** 领走一条；无到期事件返回 null。leaseMs null = 缺省。 */
    public Claimed claim(Long leaseMs, String claimer) {
        return claim(leaseMs, claimer, null, null);
    }

    /**
     * 分片版 claim：shardIndex/shardCount 两参同传（都 null = 全局 FIFO 兼容旧面）
     * 只领本片行——同 project 恒同片、片内入队序，N 片并行消费时同 project 天然
     * 串行（评估读沿链既有域名对齐，跨片并发即裂域）。片号归属由服务端哈希定，
     * 消费端只报「我是第 i 片 / 共 n 片」。
     */
    public Claimed claim(Long leaseMs, String claimer, Integer shardIndex, Integer shardCount) {
        long lease = leaseMs == null ? DEFAULT_LEASE_MS : leaseMs;
        if (lease < 1 || lease > MAX_LEASE_MS) {
            throw new BadRequestException("lease_ms must be between 1 and " + MAX_LEASE_MS);
        }
        if (shardIndex == null != (shardCount == null)) {
            throw new BadRequestException("shard_index and shard_count must be passed together");
        }
        if (shardCount != null) {
            if (shardCount < 1 || shardCount > MAX_SHARD_COUNT) {
                throw new BadRequestException("shard_count must be between 1 and " + MAX_SHARD_COUNT);
            }
            if (shardIndex < 0 || shardIndex >= shardCount) {
                throw new BadRequestException("shard_index must be in [0, shard_count)");
            }
        }
        long now = System.currentTimeMillis();
        List<Map<String, Object>> rows = events.claimNext(now, now - lease, claimer, shardIndex, shardCount);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        return new Claimed(((Number) r.get("event_id")).longValue(), (String) r.get("context_id"),
                (String) r.get("project_id"), fromJson((String) r.get("payload_json")),
                ((Number) r.get("attempts")).intValue(), ((Number) r.get("claimed_at")).longValue(),
                ((Number) r.get("created_at")).longValue());
    }

    /** 落定：failed=true → status=failed（消费端异常，result 携错误摘要）；仅 claimed 态。 */
    public void markDone(long eventId, boolean failed, Map<String, Object> result) {
        String status = failed ? "failed" : "done";
        int n = events.markDone(eventId, status, toJson(result == null ? Map.of() : result),
                System.currentTimeMillis());
        if (n == 0) {
            throw new BadRequestException("closeout-event " + eventId + " is not in claimed state");
        }
        log.info("closeout-event {} {}", eventId, status);
    }

    /** 回放取走（take 语义）；project null = 不过滤。UPDATE RETURNING 无序保证，
     *  consumed_at 升序排定（同毫秒 tie-break event_id——回放按完成先后播报）。 */
    public List<ResultItem> takeResults(String projectId) {
        List<ResultItem> out = new ArrayList<>();
        for (Map<String, Object> r : events.takeUndelivered(projectId, System.currentTimeMillis())) {
            out.add(new ResultItem(((Number) r.get("event_id")).longValue(), (String) r.get("context_id"),
                    (String) r.get("project_id"), (String) r.get("status"),
                    fromJson((String) r.get("result_json")), ((Number) r.get("consumed_at")).longValue(),
                    ((Number) r.get("created_at")).longValue()));
        }
        out.sort(java.util.Comparator.comparingLong(ResultItem::consumedAt)
                .thenComparingLong(ResultItem::eventId));
        if (!out.isEmpty()) {
            log.info("closeout-events delivered project={} count={}", projectId, out.size());
        }
        return out;
    }

    /** 入参须是存在的 session 层 context（与 promotion-scan 同口径——事件就是会话收尾）。 */
    private String requireSessionContext(String contextId) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        String layer = contexts.layerOf(contextId);
        if (layer == null) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        if (!"session".equals(layer)) {
            throw new BadRequestException("closeout-event expects a session-layer context, got layer: " + layer);
        }
        return layer;
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, JSON_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored json is not valid: " + e.getOriginalMessage(), e);
        }
    }

    private String toJson(Map<String, Object> m) {
        try {
            return json.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("payload is not serializable: " + e.getOriginalMessage(), e);
        }
    }
}
