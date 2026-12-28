package com.meew.service.schedule;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.exception.BadRequestException;
import com.meew.repository.ContextRepository;
import com.meew.repository.MemoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 定时任务定义策略：任务判定、创建/更新整形、结构校验与技能 / flow 引用解析。
 *
 * 纯定义面，不写库、不碰运行时；写路径由 MemoryWriteService 调用门面，
 * 运行时补丁 / 依赖边仍在 ScheduleService 及其后续拆分。
 */
@Service
public class ScheduleDefinitionPolicy {

    private static final Logger log = LoggerFactory.getLogger(ScheduleDefinitionPolicy.class);
    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};

    /** 调度核独占的运行时 / 统计 meta 键：提交面上剥离，旧值合并时自然保留。 */
    private static final Set<String> RUNTIME_KEYS =
            Set.of("status", "next_fire", "events", "locked_by", "lock_heartbeat", "calls", "wins");

    /** meta.status 的外部合法值域（用户启停）；from-state 迁移合法性归调度核对账。 */
    private static final Set<String> EXTERNAL_STATUSES = Set.of("armed", "suspended");

    private static final Pattern FUNCALL_HEAD = Pattern.compile("^\\s*\\(\\s*funcall\\s+([^\\s()]+)");
    private static final Pattern INTENT_HEAD = Pattern.compile("^\\s*\\(\\s*intent\\b");
    private static final Pattern FLOWCALL_HEAD = Pattern.compile("^\\s*\\(\\s*flowcall\\b");
    private static final Pattern FLOWCALL_NAME = Pattern.compile("^\\s*\\(\\s*flowcall\\s+'?([^\\s)]+)");

    private final MemoryRepository mems;
    private final ContextRepository contexts;
    private final ObjectMapper json;

    public ScheduleDefinitionPolicy(MemoryRepository mems, ContextRepository contexts, ObjectMapper json) {
        this.mems = mems;
        this.contexts = contexts;
        this.json = json;
    }

    /** 任务提交判定（写面唯一谓词，与隔离 / 清单 / GC 面 sql 同键）。 */
    public boolean isTask(Map<String, Object> meta) {
        return meta != null && meta.containsKey("schedule");
    }

    /** 创建整形：非任务返回 null；任务返回整形后的提交 meta（注入 status=armed，
     *  next_fire 随写带入，其余运行时键剥离）。校验失败 400。 */
    public Map<String, Object> prepareCreate(String contextId, String kind, String value, Map<String, Object> meta) {
        if (!isTask(meta)) {
            return null;
        }
        validateDefinition(contextId, kind, value, meta);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : meta.entrySet()) {
            String k = e.getKey();
            if (RUNTIME_KEYS.contains(k)) {
                if ("next_fire".equals(k)) {
                    out.put(k, e.getValue()); // 创建随写带入；此后调度核独占（update 剥离）
                } else {
                    logRuntimeStripped("create", k);
                }
                continue;
            }
            out.put(k, e.getValue());
        }
        out.put("status", "armed"); // 服务端注入：创建即布防
        return out;
    }

    /** 更新整形：非任务返回 null；任务校验后剥离全部运行时键。meta.status 的外部合法值
     *  = armed / suspended（用户启停），其余值域 400。 */
    public Map<String, Object> prepareUpdate(String contextId, String kind, String effectiveValue,
                                             Map<String, Object> submission) {
        if (!isTask(submission)) {
            return null;
        }
        validateDefinition(contextId, kind, effectiveValue, submission);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : submission.entrySet()) {
            String k = e.getKey();
            if (RUNTIME_KEYS.contains(k)) {
                if ("status".equals(k)) {
                    if (!(e.getValue() instanceof String s) || !EXTERNAL_STATUSES.contains(s)) {
                        throw new BadRequestException(
                                "task status is scheduler-managed; only armed/suspended may be submitted (got: "
                                        + e.getValue() + ")");
                    }
                    out.put(k, e.getValue()); // 用户启停：合并时覆盖旧值（armed ↔ suspended）
                } else {
                    logRuntimeStripped("update", k); // next_fire / events / 租约 / 统计：保留库内现值
                }
                continue;
            }
            out.put(k, e.getValue());
        }
        return out;
    }

    /** 任务定义校验（创建与更新同规则）：kind / 挂靠层 / 任务体三态 / 引用技能 / schedule
     *  结构 / budget 口径 / deadline 类型。解析（cron 语法、时刻合法性）归宿主调度核。 */
    private void validateDefinition(String contextId, String kind, String value, Map<String, Object> meta) {
        if (!"funcall".equals(kind)) {
            throw new BadRequestException("scheduled task must be kind=funcall (got: " + kind + ")");
        }
        String layer = contexts.layerOf(contextId);
        if (!"root".equals(layer) && !"project".equals(layer)) {
            throw new BadRequestException("scheduled task must hang on a root/project context (got layer: " + layer + ")");
        }
        if (value == null || value.isBlank()) {
            throw new BadRequestException("scheduled task requires a value body: (funcall <skill> ...) or (intent \"...\")");
        }
        String skill = referencedSkill(value); // 两态之外的形态 400（含 null body 的兜底）
        if (skill != null) {
            List<Map<String, Object>> rows = resolveSkill(contextId, skill);
            if (rows.isEmpty()) {
                throw new BadRequestException("scheduled task references unknown skill: " + skill);
            }
            Map<String, Object> r = rows.get(0);
            String skillKind = (String) r.get("kind");
            if (!"defn".equals(skillKind) && !"funcall".equals(skillKind)) {
                throw new BadRequestException("scheduled task references non-executable kind: " + skill + " (" + skillKind + ")");
            }
            if (isTask(fromJson((String) r.get("meta_json")))) {
                throw new BadRequestException("a scheduled task cannot reference another task: " + skill);
            }
        }
        validateScheduleStructure(meta.get("schedule"));
        validateBudget(meta.get("budget"));
        Object deadline = meta.get("deadline");
        if (deadline != null && (!(deadline instanceof Number n) || n.longValue() <= 0)) {
            throw new BadRequestException("meta.deadline must be a positive epoch-ms number");
        }
    }

    /** schedule 键结构齐备性（type 分支必填项与原语类型；多余键透传不拒）。 */
    private static void validateScheduleStructure(Object o) {
        if (!(o instanceof Map<?, ?> sch)) {
            throw new BadRequestException("meta.schedule must be an object: {type: cron|at|every, ...}");
        }
        Object type = sch.get("type");
        if (!(type instanceof String t) || !ScheduleValues.SCHEDULE_TYPES.contains(t)) {
            throw new BadRequestException("meta.schedule.type must be one of cron/at/every (got: " + type + ")");
        }
        switch (t) {
            case "cron" -> requireText(sch.get("expr"), "meta.schedule.expr (cron expression)");
            case "at" -> requireText(sch.get("at"), "meta.schedule.at (ISO-8601 instant)");
            case "every" -> {
                if (!(sch.get("every") instanceof Number n) || n.doubleValue() <= 0) {
                    throw new BadRequestException("meta.schedule.every must be a positive number of seconds");
                }
            }
            default -> { }
        }
    }

    /** budget 一期口径：llm_calls 计数；tokens 加载期诚实拒绝。 */
    private static void validateBudget(Object o) {
        if (o == null) {
            return;
        }
        if (!(o instanceof Map<?, ?> b)) {
            throw new BadRequestException("meta.budget must be an object: {llm_calls?, tokens?, owner?}");
        }
        if (b.get("tokens") != null) {
            throw new BadRequestException("token budget is not supported yet (llm_calls only); drop budget.tokens");
        }
        Object calls = b.get("llm_calls");
        if (calls != null && (!(calls instanceof Number n) || n.intValue() <= 0)) {
            throw new BadRequestException("meta.budget.llm_calls must be a positive integer");
        }
    }

    private static void requireText(Object o, String what) {
        if (!(o instanceof String s) || s.isBlank()) {
            throw new BadRequestException("meta.schedule is missing " + what);
        }
    }

    /** 任务体引用的技能名：调用态返回技能名（剥符号引号 `'名`），意图态/流程调用态返回 null。 */
    public static String referencedSkill(String value) {
        Matcher m = FUNCALL_HEAD.matcher(value);
        if (m.find()) {
            String head = m.group(1);
            if (!head.startsWith("'")) {
                throw new BadRequestException(
                        "scheduled task funcall skill must be quoted ('skill); positional call syntax belongs to task bodies, not flow DSL");
            }
            return head.substring(1);
        }
        if (INTENT_HEAD.matcher(value).find()) {
            return null;
        }
        if (FLOWCALL_HEAD.matcher(value).find()) {
            return null;
        }
        throw new BadRequestException(
                "scheduled task value must start with (funcall <skill> ...), (intent \"...\"), or (flowcall 'flow ...)");
    }

    /** 调用态引用解析：沿挂靠链就近遮蔽（与 get 按名取同链序）。 */
    public List<Map<String, Object>> resolveSkill(String contextId, String name) {
        for (String cid : contexts.chainIds(contextId)) {
            List<Map<String, Object>> rows = mems.functionRowByName(cid, name);
            if (!rows.isEmpty()) {
                return rows;
            }
        }
        return List.of();
    }

    /** flowcall 引用的 flow 名（任务体写法 `'名`；引号由正则可选吃）。 */
    public static String referencedFlow(String value) {
        if (!FLOWCALL_HEAD.matcher(value).find()) {
            return null;
        }
        Matcher m = FLOWCALL_NAME.matcher(value);
        return m.find() ? m.group(1) : null;
    }

    public List<Map<String, Object>> resolveFlow(String contextId, String name) {
        for (String cid : contexts.chainIds(contextId)) {
            List<Map<String, Object>> rows = mems.functionRowByName(cid, name).stream()
                    .filter(r -> "flow".equals(r.get("kind")))
                    .toList();
            if (!rows.isEmpty()) {
                return rows;
            }
        }
        return List.of();
    }

    private void logRuntimeStripped(String phase, String key) {
        log.warn("client meta passthrough of scheduler-managed key '{}' stripped on {} (scheduler-owned)", key, phase);
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored meta is not valid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
