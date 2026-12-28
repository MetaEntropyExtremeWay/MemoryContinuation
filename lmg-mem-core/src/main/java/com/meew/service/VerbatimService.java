package com.meew.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.config.VerbatimProperties;
import com.meew.exception.BadRequestException;
import com.meew.repository.ContextRepository;
import com.meew.repository.VerbatimOutboxRepository;
import com.meew.repository.VerbatimRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 原文层（verbatim）写路径：bulk 追加、零 LLM——直存即落库，向量化经
 * verbatim_outbox 异步（与条目面 recording 同纪律：主表行 + pending 事件同事务）。
 *
 * 两类两物：原文重时间不重蒸馏，本服务不碰检索 / 强化 / 晋升（那些是条目面
 * 生命周期的事）；seq 在事务内以 max(seq)+1 续接，context 维持严格单调——
 * 时间序读面与聚团（时间邻接窗）的排序锚。并发同 context 双 bulk 撞唯一索引
 * 时整批回滚（调用方幂等重发即可，原文追加无部分成功语义）。
 */
@Service
public class VerbatimService {

    private static final Logger log = LoggerFactory.getLogger(VerbatimService.class);

    /** 定义域（引擎式口径）：user 轮原话 + assistant 轮 text 块正文；工具组走 meta 挂靠。 */
    private static final Set<String> ROLES = Set.of("user", "assistant");
    private static final int MAX_ROWS_PER_CALL = 500;
    private static final int MAX_TEXT_CHARS = 64_000;

    private final VerbatimRepository verbatims;
    private final VerbatimOutboxRepository verbatimOutbox;
    private final ContextRepository contexts;
    private final ObjectMapper json;
    private final VerbatimProperties cfg;

    public VerbatimService(VerbatimRepository verbatims, VerbatimOutboxRepository verbatimOutbox,
                           ContextRepository contexts, ObjectMapper json, VerbatimProperties cfg) {
        this.verbatims = verbatims;
        this.verbatimOutbox = verbatimOutbox;
        this.contexts = contexts;
        this.json = json;
        this.cfg = cfg;
    }

    /** bulk 行（controller 映射自 DTO；role/text 校验在服务内）。 */
    public record Row(String role, String text, Long ts, Map<String, Object> meta) {}

    public record BulkResult(int written, List<String> vbIds) {}

    /**
     * 追加一批原文行：全批一个事务（校验不过 / 唯一索引冲突 = 整批拒绝，无部分成功）。
     * ts 缺省服务端时钟（回放 / 补写场景客户端自带原会话时刻）。
     */
    @Transactional
    public BulkResult bulkAppend(String contextId, List<Row> rows) {
        if (contextId == null || contextId.isBlank()) {
            throw new BadRequestException("context_id is required");
        }
        if (rows == null || rows.isEmpty()) {
            throw new BadRequestException("rows must not be empty");
        }
        if (rows.size() > MAX_ROWS_PER_CALL) {
            throw new BadRequestException("rows exceed " + MAX_ROWS_PER_CALL + " per call");
        }
        if (!contexts.exists(contextId)) {
            throw new BadRequestException("unknown context_id: " + contextId);
        }
        long now = System.currentTimeMillis();
        int seq = verbatims.maxSeq(contextId);
        List<String> ids = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.role() == null || !ROLES.contains(r.role())) {
                throw new BadRequestException("rows[" + i + "].turn_role must be user or assistant");
            }
            if (r.text() == null || r.text().isBlank()) {
                throw new BadRequestException("rows[" + i + "].text is required");
            }
            if (r.text().length() > MAX_TEXT_CHARS) {
                throw new BadRequestException("rows[" + i + "].text exceeds " + MAX_TEXT_CHARS + " chars");
            }
            String id = UUID.randomUUID().toString();
            verbatims.insert(id, contextId, ++seq, r.ts() != null ? r.ts() : now,
                    r.role(), r.text(), toJson(r.meta()), now);
            verbatimOutbox.enqueue(id, "index", now);
            ids.add(id);
        }
        log.info("verbatim bulk ctx={} rows={} seq_to={}", contextId, ids.size(), seq);
        return new BulkResult(ids.size(), ids);
    }

    /**
     * TTL 过期清扫：created_at 距今超过 ttl-ms 的行硬删（verbatim_outbox 先清、
     * 行后删、verbatim_vec 经 FK 级联），两删同事务。锚 created_at 而非 ts——
     * ts 是客户端可带的行时刻（回放 / 补写对齐原会话），锚它会让补写语料
     * 写入即过期；created_at 是服务端写入口径，TTL 语义 =「落库后存活时长」。
     * 返回删除行数（调度壳 VerbatimGcWorker 周期调用；测试直调）。
     */
    @Transactional
    public int sweepExpired() {
        long cutoff = System.currentTimeMillis() - cfg.ttlMs();
        VerbatimRepository.ExpiredCounts c = verbatims.deleteExpired(cutoff);
        if (c.rows() > 0) {
            log.info("verbatim ttl sweep cutoff={} rows={} outboxes={}", cutoff, c.rows(), c.outboxes());
        }
        return c.rows();
    }

    private String toJson(Map<String, Object> m) {
        try {
            return json.writeValueAsString(m == null ? Map.of() : m);
        } catch (Exception e) {
            throw new BadRequestException("meta is not serializable: " + e.getMessage());
        }
    }
}
