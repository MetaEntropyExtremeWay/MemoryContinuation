package com.meew.service;

import com.meew.config.FunctionProperties;

import com.meew.repository.MemoryRepository;
import com.meew.exception.NotFoundException;
import com.meew.exception.TooManyRequestsException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 取回口的 body 面服务（/memories/get facet=body 与缺省 auto-route 的非 is 分支）。
 * 定位归 get 的 item() 单次完成（kind 判定与 value 取值都吃已定位行，不沿链重走），
 * 本服务按 mem_id PK 取 value 原文并收口计量——全 API 唯一暴露 value 的面（其余
 * 端点白名单硬保证不泄）。旧 facet=defn/flow 派发闸已删：kind 严格性归 get 的
 * kind 参数（不符 404，校验 miss 由 get 调 {@link #auditMiss} 留痕），本服务只认
 * 已定位行。计量两道闸：频控（防刷语义：单机版无调用方身份，全局固定窗口计数，
 * 超限 429；只计命中取值，miss 不耗额度）与审计（按实际 kind 选事件：defn /
 * funcall → function_fetch；flow → flow_full_injected）。审计行即时提交（方法
 * 不开事务：miss / 拒绝路径抛异常也不回滚留痕——若包进事务，异常回滚恰好吞掉
 * miss 的审计行）。
 *
 * funcall 写入未带 value（recording 只强制 defn）时正常返回空串，不猜语义。
 */
@Service
public class FunctionService {

    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};

    private static final Logger log = LoggerFactory.getLogger(FunctionService.class);

    private final MemoryRepository mems;
    private final FunctionProperties cfg;
    private final ObjectMapper json;
    private final AuditService auditLog;

    // 固定窗口全局计数（JVM 内，窗口翻滚无排队；读写都在 synchronized 内）
    private long windowStart;
    private long count;

    public FunctionService(MemoryRepository mems, FunctionProperties cfg,
                           ObjectMapper json, AuditService auditLog) {
        this.mems = mems;
        this.cfg = cfg;
        this.json = json;
        this.auditLog = auditLog;
    }

    /** 取回结果：value 原文 + meta（含注入的 version）。 */
    public record Fetched(String memId, String name, String kind, String value, Map<String, Object> meta) {}

    /** body 面取值（调用前提：get 已定位该行且 kind 校验通过）：按 mem_id PK 取
     *  value（active 限定——分发口不给死代码；定位与取值之间行被销毁是罕见竞态，
     *  按 miss 留痕后 404）+ 频控 + 按实际 kind 选审计事件。 */
    public Fetched fetchBody(String memId) {
        List<Map<String, Object>> rows = mems.functionRowById(memId);
        if (rows.isEmpty()) {
            auditMiss(memId, null, null);
            throw new NotFoundException("memory not found");
        }
        Map<String, Object> r = rows.get(0);
        String kind = (String) r.get("kind");
        // 只计命中取值（校验 miss / 行消失的廉价拒绝不耗额度——探查性 miss 不吃光窗口）；
        // 超限在审计 hit 行之前抛，限流调用仍不入审计（口径不变）
        rateLimit();
        if ("flow".equals(kind)) {
            auditLog.insert("flow_full_injected", memId, null, (String) r.get("name"), "flow", true, null);
        } else {
            auditLog.insert("function_fetch", memId, null, (String) r.get("name"), kind, true, null);
        }
        return fetchedOf(r);
    }

    /** miss 留痕（get 校验轴调用：kind 不符 404 前置留痕、typed 探测未找到；即时提交语义同类注）。 */
    public void auditMiss(String memId, String name, String kind) {
        auditLog.insert("function_fetch", memId, null, name, kind, false, null);
    }

    private Fetched fetchedOf(Map<String, Object> r) {
        Map<String, Object> meta = new LinkedHashMap<>(fromJson((String) r.get("meta_json")));
        meta.put("version", ((Number) r.get("version")).intValue()); // 派生字段读出注入（与 item/search 同口径）
        return new Fetched((String) r.get("mem_id"), (String) r.get("name"), (String) r.get("kind"),
                (String) r.get("value"), meta);
    }

    /** 超限抛 429。被限流调用不入 audit 表（hit 语义是「取到 body」），日志 WARN 留痕。 */
    private void rateLimit() {
        if (cfg.rateLimit() == 0) {
            return; // 显式关闭
        }
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (now - windowStart >= cfg.rateWindowMs()) {
                windowStart = now;
                count = 0;
            }
            count++;
            if (count > cfg.rateLimit()) {
                log.warn("function rate limit exceeded: {} calls in window {}ms", count, cfg.rateWindowMs());
                throw new TooManyRequestsException(
                        "rate limit exceeded: max " + cfg.rateLimit() + " per " + cfg.rateWindowMs() + "ms");
            }
        }
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
