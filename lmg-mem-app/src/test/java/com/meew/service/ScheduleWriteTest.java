package com.meew.service;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 定时任务写面集成测试：创建校验（kind / 挂靠层 / 任务体两态 / 引用技能 / budget 口径）、
 * meta 运行时键分区（create 注入 armed、update 保留库内现值 + 用户启停值域）、
 * 依赖边生命周期（登记 → destroy 反查 409 → 换绑/销毁摘除）、薄端点三面（清单过滤分页 /
 * 历史分页 / run 行写入校验 + 滚动清理）。任务 = kind=funcall + meta.schedule，
 * 写走既有 skill-save；类内 sc- 前缀隔离（共享测试库纪律）。
 */
public class ScheduleWriteTest extends LifecycleHarness {

    @SuppressWarnings("unchecked")
    private Map<String, Object> post(Map<String, Object> body) {
        return (Map<String, Object>) rest.postForObject("/memories/skill-save", body, Map.class);
    }

    private Map<String, Object> taskBody(String ctx, String name, String kind, String value, Map<String, Object> meta) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("context_id", ctx);
        body.put("kind", kind);
        body.put("name", name);
        body.put("doc", "schedule test task " + name);
        body.put("value", value);
        body.put("meta", meta);
        return body;
    }

    private static Map<String, Object> every(long seconds) {
        Map<String, Object> sch = new LinkedHashMap<>();
        sch.put("type", "every");
        sch.put("every", seconds);
        return sch;
    }

    private static Map<String, Object> metaWith(Map<String, Object> schedule, Object... kv) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("schedule", schedule);
        for (int i = 0; i < kv.length; i += 2) {
            meta.put((String) kv[i], kv[i + 1]);
        }
        return meta;
    }

    @Test
    void createValidatesKindLayerBodyReferenceBudget() {
        ctx("/sc-w1", "/root", "project");
        ctx("/sc-w1s", "/root", "session");
        rec("/sc-w1", "sc-digest-skill", "digest skill", "(define (sc-digest-skill x) x)", null);

        // 正路：调用态（引用存在技能；v9 约定技能名带符号引号，按裸名解析）+ 意图态（无引用）都成立
        Map<String, Object> call = post(taskBody("/sc-w1", "sc-nightly-digest", "funcall",
                "(funcall 'sc-digest-skill :format \"markdown\")", metaWith(every(3600))));
        assertThat(call).doesNotContainKey("error");
        Map<String, Object> intent = post(taskBody("/sc-w1", "sc-watch-intent", "funcall",
                "(intent \"每晚检查一次动态并汇总\")", metaWith(every(86400))));
        assertThat(intent).doesNotContainKey("error");

        assertThat(post(taskBody("/sc-w1", "sc-bad-kind", "defn", "(define (x y) y)", metaWith(every(60))))
                .get("error")).asString().contains("kind=funcall");
        assertThat(post(taskBody("/sc-w1s", "sc-bad-layer", "funcall", "(intent \"x\")", metaWith(every(60))))
                .get("error")).asString().contains("root/project");
        assertThat(post(taskBody("/sc-w1", "sc-bad-body", "funcall", "do-stuff-now", metaWith(every(60))))
                .get("error")).asString().contains("(funcall").contains("(intent");
        assertThat(post(taskBody("/sc-w1", "sc-no-skill", "funcall", "(funcall 'sc-no-such-skill)", metaWith(every(60))))
                .get("error")).asString().contains("unknown skill");
        assertThat(post(taskBody("/sc-w1", "sc-unquoted-funcall", "funcall", "(funcall sc-no-such-skill)", metaWith(every(60))))
                .get("error")).asString().contains("must be quoted");
        assertThat(post(taskBody("/sc-w1", "sc-token-budget", "funcall", "(intent \"x\")",
                metaWith(every(60), "budget", Map.of("tokens", 5000))))
                .get("error")).asString().contains("token budget");
        assertThat(post(taskBody("/sc-w1", "sc-zero-every", "funcall", "(intent \"x\")",
                metaWith(every(0))))
                .get("error")).asString().contains("positive number");
        Map<String, Object> noExpr = new LinkedHashMap<>();
        noExpr.put("type", "cron");
        assertThat(post(taskBody("/sc-w1", "sc-cron-no-expr", "funcall", "(intent \"x\")",
                metaWith(noExpr)))
                .get("error")).asString().contains("expr");

        // 任务不可引用任务
        assertThat(post(taskBody("/sc-w1", "sc-ref-task", "funcall", "(funcall 'sc-watch-intent)", metaWith(every(60))))
                .get("error")).asString().contains("cannot reference another task");
    }

    @Test
    void createInjectsArmedAndStripsRuntime() {
        ctx("/sc-w2", "/root", "project");
        Map<String, Object> resp = post(taskBody("/sc-w2", "sc-armed-inject", "funcall", "(intent \"x\")",
                metaWith(every(600), "next_fire", 123L, "status", "done", "calls", 99, "wins", 98,
                        "events", List.of(Map.of("code", "boot")), "locked_by", "host-1")));
        assertThat(resp).doesNotContainKey("error");
        Map<String, Object> meta = itemMeta((String) resp.get("mem_id"));
        assertThat(meta.get("status")).isEqualTo("armed"); // 服务端注入（提交的 done 被顶掉）
        assertThat(((Number) meta.get("next_fire")).longValue()).isEqualTo(123L); // 创建随写带入
        assertThat(meta).doesNotContainKeys("calls", "wins", "events", "locked_by"); // 运行时键剥离
    }

    @Test
    void updatePreservesRuntimeAndAcceptsSuspendOnly() {
        ctx("/sc-w3", "/root", "project");
        Map<String, Object> resp = post(taskBody("/sc-w3", "sc-upd-task", "funcall", "(intent \"x\")",
                metaWith(every(600), "next_fire", 1000L)));
        String id = (String) resp.get("mem_id");

        // 模拟调度核回写（运行时迁移 + 统计——经 SQL，API 面对这些键只读）
        db.update("""
                UPDATE memories SET meta = meta ||
                    '{"status":"running","next_fire":999,"calls":5,"wins":4}'::jsonb
                WHERE mem_id = ?
                """, id);

        // 整条替换：外部只改得了定义与用户启停——next_fire 提交被剥、库内现值保留
        Map<String, Object> upd = post(taskBody("/sc-w3", "sc-upd-task", "funcall", null,
                metaWith(every(1200), "status", "suspended", "next_fire", 777)));
        assertThat(upd).doesNotContainKey("error");
        Map<String, Object> meta = itemMeta(id);
        assertThat(meta.get("status")).isEqualTo("suspended"); // 用户启停合法
        assertThat(((Number) meta.get("next_fire")).longValue()).isEqualTo(999L); // 调度核独占
        assertThat(((Number) meta.get("calls")).intValue()).isEqualTo(5); // 统计不冲不掉
        assertThat(((Number) ((Map<?, ?>) meta.get("schedule")).get("every")).longValue()).isEqualTo(1200L); // 定义可改

        // 运行时态值域：外部提交非 armed/suspended 一律 400
        assertThat(post(taskBody("/sc-w3", "sc-upd-task", "funcall", null,
                metaWith(every(1200), "status", "running")))
                .get("error")).asString().contains("armed/suspended");
    }

    @Test
    @SuppressWarnings("unchecked")
    void edgeLifecycleAndDestroy409() {
        ctx("/sc-e", "/root", "project");
        String skill = rec("/sc-e", "sc-edge-skill", "edge skill", "(define (sc-edge-skill x) x)", null);
        Map<String, Object> resp = post(taskBody("/sc-e", "sc-edge-task", "funcall",
                "(funcall 'sc-edge-skill)", metaWith(every(3600))));
        assertThat(resp).doesNotContainKey("error");
        String task = (String) resp.get("mem_id");

        // 引用登记在被引用技能的 meta.links（依赖边写面），下述 409 即其反查消费面

        // 被引用技能的 destroy 被依赖反查挡下（409 附 dependents = 受影响任务名单）
        Map<String, Object> blocked = rest.postForObject("/memories/destroy", Map.of("mem_id", skill), Map.class);
        assertThat(blocked.get("error")).asString().contains("dependents");
        assertThat((List<Object>) blocked.get("dependents")).contains(task);

        // 任务自身销毁无依赖阻挡；销毁即摘边 + 清执行历史
        String run = postRun(task, "scheduled", "ok", 1000L, 2000L, "done", null);
        assertThat(run).isNotBlank();
        assertThat(rest.postForObject("/memories/destroy", Map.of("mem_id", task), Map.class)
                .get("status")).isEqualTo("destroyed");
        assertThat(db.queryForObject("SELECT count(*) FROM sched_run WHERE task_id = ?", Integer.class, task))
                .isZero();

        // 边已摘除：技能销毁不再被挡
        assertThat(rest.postForObject("/memories/destroy", Map.of("mem_id", skill), Map.class)
                .get("status")).isEqualTo("destroyed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void runEndpointsValidatePageAndRoll() {
        ctx("/sc-r", "/root", "project");
        Map<String, Object> resp = post(taskBody("/sc-r", "sc-run-task", "funcall", "(intent \"x\")",
                metaWith(every(600))));
        String task = (String) resp.get("mem_id");

        assertThat(postRun(task, "scheduled", "ok", 1000L, 2000L, "done", null)).isNotBlank();
        assertThat(postRun(task, "scheduled", "missed", 3000L, null, null, "mem-unreachable")).isNotBlank();

        Map<String, Object> page = rest.getForObject("/sched-runs?task={t}", Map.class, task);
        assertThat(((Number) page.get("total")).intValue()).isEqualTo(2);
        List<Map<String, Object>> runs = (List<Map<String, Object>>) page.get("runs");
        assertThat(((Number) runs.get(0).get("started_at")).longValue()).isEqualTo(3000L); // DESC
        assertThat(runs.get(0).get("trigger")).isEqualTo("scheduled"); // API 面 trigger（物理列 trigger_kind 映射）
        assertThat(((Number) runs.get(0).get("finished_at")).longValue()).isEqualTo(3000L); // missed 起止同刻
        assertThat(runs.get(1).get("failure_reason")).isNull();
        assertThat(runs.get(1).get("output")).isEqualTo("done");

        // 校验面：未知任务 404 / 非任务 400 / 值域 400 / 缺参 400
        assertThat(runErr("00000000-0000-0000-0000-000000000000", "scheduled", "ok", 1L))
                .contains("task not found");
        String skill = rec("/sc-r", "sc-run-skill", "s", "(define (sc-run-skill x) x)", null);
        assertThat(runErr(skill, "scheduled", "ok", 1L)).contains("not a scheduled task");
        assertThat(runErr(task, "asap", "ok", 1L)).contains("scheduled/run-now");
        assertThat(runErr(task, "scheduled", "pending", 1L)).contains("ok/failed/missed/skipped");
        assertThat(runErr(task, "scheduled", "ok", null)).contains("started_at");
        assertThat(runErr(task, "scheduled", "ok", 5000L, 4000L)).contains("finished_at");
        assertThat(rest.getForObject("/sched-runs", Map.class))
                .containsKey("error"); // task 必填

        // 滚动清理：seed 205 行 + 新写一行 → 保留最新 200（写入时顺带，无独立 worker）
        db.update("""
                INSERT INTO sched_run (run_id, task_id, trigger_kind, status, started_at, finished_at, output)
                SELECT 'seed-' || g, ?, 'scheduled', 'ok', 5000 + g, 5000 + g, ''
                FROM generate_series(1, 205) g
                """, task);
        assertThat(postRun(task, "run-now", "ok", 9_000_000L, 9_000_001L, "manual", null)).isNotBlank();
        assertThat(db.queryForObject("SELECT count(*) FROM sched_run WHERE task_id = ?", Integer.class, task))
                .isEqualTo(200);
        assertThat(db.queryForObject(
                "SELECT count(*) FROM sched_run WHERE task_id = ? AND started_at <= 5006", Integer.class, task))
                .isZero(); // 最旧的 8 行（两条 API 首写 + seed 5001–5006）已滚出，窗内最小 5007
        assertThat(db.queryForObject(
                "SELECT count(*) FROM sched_run WHERE task_id = ? AND started_at = 9000000", Integer.class, task))
                .isEqualTo(1); // 最新一行在窗内
    }

    @Test
    @SuppressWarnings("unchecked")
    void runTelemetryRoundtripAndLegacyCompat() {
        ctx("/sc-t", "/root", "project");
        Map<String, Object> resp = post(taskBody("/sc-t", "sc-tele-task", "funcall", "(intent \"x\")",
                metaWith(every(600))));
        String task = (String) resp.get("mem_id");

        // 旧形态（不带遥测字段）不破：写入照常、读回三字段全 NULL
        assertThat(postRun(task, "scheduled", "ok", 1000L, 2000L, "plain", null)).isNotBlank();
        Map<String, Object> page = rest.getForObject("/sched-runs?task={t}", Map.class, task);
        Map<String, Object> row = ((List<Map<String, Object>>) page.get("runs")).get(0);
        assertThat(row.get("flow_snapshot")).isNull();
        assertThat(row.get("llm_breakdown")).isNull();
        assertThat(row.get("skills")).isNull();

        // 新形态：三遥测往返（JSONB 嵌套对象进出，不做 JSON-in-string 双重转义）
        Map<String, Object> body = postRunBody(task, "scheduled", "ok", 3000L, new Long[] { 4000L });
        body.put("output", "telemetry run");
        body.put("flow_snapshot", "(then (task \"a\" (code 1) #:terminal #t))");
        body.put("llm_breakdown", Map.of(
                "gather", Map.of("calls", 1, "promptTokens", 120, "completionTokens", 30),
                "format", Map.of("calls", 1, "promptTokens", 200, "completionTokens", 45)));
        body.put("skills", List.of(Map.of("name", "square", "version", 3)));
        Map<String, Object> created = (Map<String, Object>) rest.postForObject("/sched-runs", body, Map.class);
        assertThat(created).doesNotContainKey("error");

        page = rest.getForObject("/sched-runs?task={t}", Map.class, task);
        row = ((List<Map<String, Object>>) page.get("runs")).get(0); // started_at DESC → 最新在前
        assertThat(row.get("flow_snapshot")).isEqualTo("(then (task \"a\" (code 1) #:terminal #t))");
        Map<String, Object> breakdown = (Map<String, Object>) row.get("llm_breakdown");
        assertThat(((Map<String, Object>) breakdown.get("gather")).get("calls")).isEqualTo(1);
        assertThat(((Map<String, Object>) breakdown.get("format")).get("completionTokens")).isEqualTo(45);
        List<Map<String, Object>> skills = (List<Map<String, Object>>) row.get("skills");
        assertThat(skills).hasSize(1);
        assertThat(skills.get(0).get("name")).isEqualTo("square");
        assertThat(((Number) skills.get(0).get("version")).intValue()).isEqualTo(3);

        // 校验面：llm_breakdown 值非对象 400（形态拒脏；stage / 键内容开放）
        Map<String, Object> bad = postRunBody(task, "scheduled", "ok", 5000L, new Long[0]);
        bad.put("llm_breakdown", Map.of("gather", 3));
        Map<String, Object> err = (Map<String, Object>) rest.postForObject("/sched-runs", bad, Map.class);
        assertThat((String) err.get("error")).contains("llm_breakdown");

        // 部分遥测（只带 skills）照常：三字段互相独立可选
        Map<String, Object> partial = postRunBody(task, "scheduled", "failed", 6000L, new Long[0]);
        partial.put("failure_reason", "kernel-error");
        partial.put("skills", List.of(Map.of("name", "sq", "version", 1)));
        assertThat((Map<String, Object>) rest.postForObject("/sched-runs", partial, Map.class))
                .doesNotContainKey("error");
    }

    @Test
    @SuppressWarnings("unchecked")
    void schedsListFiltersAndPaging() {
        ctx("/sc-l", "/root", "project");
        Map<String, Object> cron = post(taskBody("/sc-l", "sc-list-cron", "funcall", "(intent \"x\")",
                metaWith(new LinkedHashMap<>(Map.of("type", "cron", "expr", "0 8 * * *")))));
        assertThat(cron).doesNotContainKey("error");
        Map<String, Object> everyT = post(taskBody("/sc-l", "sc-list-every", "funcall", "(intent \"y\")",
                metaWith(every(3600))));
        assertThat(everyT).doesNotContainKey("error");
        // 挂起 second 条（用户启停面）
        assertThat(post(taskBody("/sc-l", "sc-list-every", "funcall", null,
                metaWith(every(3600), "status", "suspended")))).doesNotContainKey("error");

        Map<String, Object> all = rest.getForObject("/scheds", Map.class);
        assertThat(((Number) all.get("total")).longValue()).isGreaterThanOrEqualTo(2);
        List<String> names = ((List<Map<String, Object>>) all.get("items")).stream()
                .map(i -> (String) i.get("name")).toList();
        assertThat(names).contains("sc-list-cron", "sc-list-every");
        // 清单行内联定义 + 运行时状态，meta 注入 version（租约 CAS 读面）与 /get facet=doc 同值
        Map<String, Object> row = ((List<Map<String, Object>>) all.get("items")).stream()
                .filter(i -> "sc-list-cron".equals(i.get("name"))).findFirst().orElseThrow();
        assertThat(((Number) ((Map<?, ?>) row.get("meta")).get("version")).longValue())
                .isEqualTo(((Number) itemMeta((String) cron.get("mem_id")).get("version")).longValue());
        assertThat(row).doesNotContainKey("value"); // 白名单同 item/list

        List<Map<String, Object>> armed = (List<Map<String, Object>>) rest.getForObject(
                "/scheds?status=armed&name=sc-list", Map.class).get("items");
        assertThat(armed.stream().map(i -> i.get("name"))).containsExactly("sc-list-cron");

        List<Map<String, Object>> suspended = (List<Map<String, Object>>) rest.getForObject(
                "/scheds?status=suspended&name=sc-list", Map.class).get("items");
        assertThat(suspended.stream().map(i -> i.get("name"))).containsExactly("sc-list-every");

        List<Map<String, Object>> everyOnly = (List<Map<String, Object>>) rest.getForObject(
                "/scheds?type=every&name=sc-list", Map.class).get("items");
        assertThat(everyOnly.stream().map(i -> i.get("name"))).containsExactly("sc-list-every");

        // 归属过滤（context_id subtree）：任务天生带 context_id = 归属，宿主只拉自己 project
        // 子树——隔离在 mem 侧收口（全量返回再宿主侧过滤会暴露他 project 数据）
        ctx("/sc-l2", "/root", "project");
        assertThat(post(taskBody("/sc-l2", "sc-other-proj", "funcall", "(intent \"z\")",
                metaWith(every(3600))))).doesNotContainKey("error");
        List<Map<String, Object>> mine = (List<Map<String, Object>>) rest.getForObject(
                "/scheds?context_id=/sc-l", Map.class).get("items");
        assertThat(mine.stream().map(i -> i.get("name")))
                .contains("sc-list-cron", "sc-list-every").doesNotContain("sc-other-proj");
        List<Map<String, Object>> other = (List<Map<String, Object>>) rest.getForObject(
                "/scheds?context_id=/sc-l2", Map.class).get("items");
        assertThat(other.stream().map(i -> i.get("name"))).containsExactly("sc-other-proj");
        // subtree 深度（project 真实挂法 /root/projects/<slug>）：/root 子树收任意深度、
        // /root/projects 收其下；'/'+ 前缀边界在上面 doesNotContain 已证（/sc-l 非 /sc-l2 的 subtree）
        ctx("/root/projects/sc-lp", "/root", "project");
        assertThat(post(taskBody("/root/projects/sc-lp", "sc-deep-proj", "funcall", "(intent \"d\")",
                metaWith(every(3600))))).doesNotContainKey("error");
        List<String> underRoot = ((List<Map<String, Object>>) rest.getForObject(
                "/scheds?context_id=/root", Map.class).get("items")).stream()
                .map(i -> (String) i.get("name")).toList();
        assertThat(underRoot).contains("sc-deep-proj").doesNotContain("sc-list-cron", "sc-other-proj");
        List<String> underProjects = ((List<Map<String, Object>>) rest.getForObject(
                "/scheds?context_id=/root/projects", Map.class).get("items")).stream()
                .map(i -> (String) i.get("name")).toList();
        assertThat(underProjects).containsExactly("sc-deep-proj");

        Map<String, Object> paged = rest.getForObject("/scheds?name=sc-list&limit=1&offset=0", Map.class);
        assertThat(((Number) paged.get("total")).intValue()).isEqualTo(2);
        assertThat((List<?>) paged.get("items")).hasSize(1);

        assertThat((Object) rest.getForObject("/scheds?status=bogus", Map.class).get("error"))
                .asString().contains("armed/fired/running/done/failed/suspended");
        assertThat((Object) rest.getForObject("/scheds?type=hourly", Map.class).get("error"))
                .asString().contains("cron/at/every");
    }

    @Test
    @SuppressWarnings("unchecked")
    void runtimePatchCoversTransitionsLeaseCountersAndCas() {
        ctx("/sc-rt", "/root", "project");
        Map<String, Object> resp = post(taskBody("/sc-rt", "sc-rt-task", "funcall", "(intent \"x\")",
                metaWith(every(600), "next_fire", 1000L)));
        String task = (String) resp.get("mem_id");
        int v0 = ((Number) itemMeta(task).get("version")).intValue();

        // 校验面：非法迁移（跳终态）/ 缺 version / 空补丁 / 事件缺 at
        assertThat(rtErr(task, v0, Map.of("status", "done"))).contains("illegal task status transition");
        assertThat(rtErr(task, null, Map.of("next_fire", 5L))).contains("version is required");
        assertThat(rtErr(task, v0, Map.of())).contains("empty runtime patch");
        assertThat(rtErr(task, v0, Map.of("events", List.of(Map.of("code", "x")))))
                .contains("event requires");

        // 首次补丁：next_fire + armed→fired + 租约获取 + events → 返回新版本
        Map<String, Object> r1 = rt(task, v0, Map.of(
                "next_fire", 2000L, "status", "fired", "locked_by", "host-a", "lock_heartbeat", 1500L,
                "events", List.of(Map.of("code", "fire", "at", 1500L))));
        assertThat(((Number) r1.get("version")).intValue()).isEqualTo(v0 + 1);
        Map<String, Object> meta = itemMeta(task);
        assertThat(((Number) meta.get("next_fire")).longValue()).isEqualTo(2000L);
        assertThat(meta.get("status")).isEqualTo("fired");
        assertThat(meta.get("locked_by")).isEqualTo("host-a");

        // 迁移链：fired→running→armed（周期收尾回 armed + 计数增量 + next_fire 推进）+ 释放租约
        rt(task, v0 + 1, Map.of("status", "running"));
        rt(task, v0 + 2, Map.of("status", "armed", "release_lease", true,
                "calls_delta", 1, "wins_delta", 1, "next_fire", 3000L,
                "events", List.of(Map.of("code", "ok", "at", 2500L))));
        meta = itemMeta(task);
        assertThat(meta.get("status")).isEqualTo("armed");
        assertThat(meta).doesNotContainKeys("locked_by", "lock_heartbeat"); // 释放 = 摘键
        assertThat(((Number) meta.get("calls")).intValue()).isEqualTo(1);
        assertThat(((Number) meta.get("wins")).intValue()).isEqualTo(1);
        assertThat(((List<Map<String, Object>>) meta.get("events")).stream()
                .map(e -> e.get("code")).toList()).containsExactly("fire", "ok"); // 追加顺序

        // 版本冲突：旧版本再写 409（调度核重读 /scheds 重试的触发面）
        assertThat(rtErr(task, v0, Map.of("next_fire", 9999L))).contains("version conflict");

        // 终态封口：走到 done 后不再迁移
        rt(task, v0 + 3, Map.of("status", "fired"));
        rt(task, v0 + 4, Map.of("status", "running"));
        rt(task, v0 + 5, Map.of("status", "done"));
        assertThat(rtErr(task, v0 + 6, Map.of("status", "armed")))
                .contains("illegal task status transition");

        // 销毁行拒写（destroy 不 bump version——active 守卫兜住带旧版本的 destroyed 行）
        assertThat(rest.postForObject("/memories/destroy", Map.of("mem_id", task), Map.class)
                .get("status")).isEqualTo("destroyed");
        assertThat(rtErr(task, v0 + 6, Map.of("next_fire", 4000L))).contains("not active");
    }

    @Test
    void composeRuntimePatchCapsEventsTail() {
        Map<String, Object> meta = new LinkedHashMap<>(Map.of("status", "armed"));
        List<ScheduleService.RuntimeEvent> batch = new java.util.ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            batch.add(new ScheduleService.RuntimeEvent("e" + i, i, null));
        }
        ScheduleService.composeRuntimePatch(meta, null, null, null, null, false, null, null, batch, 3);
        ScheduleService.composeRuntimePatch(meta, 77L, null, null, null, false, null, null,
                List.of(new ScheduleService.RuntimeEvent("e6", 6, "tail")), 3);
        assertThat(((Number) meta.get("next_fire")).longValue()).isEqualTo(77L); // 非事件字段照常落
        assertThat(((List<?>) meta.get("events")).stream()
                .map(e -> (Object) ((Map<?, ?>) e).get("code")).toList())
                .containsExactly("e4", "e5", "e6"); // 两轮追加后截尾保留最近 3 条
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private String postRun(String task, String trigger, String status, Long started, Long finished,
                           String output, String failureReason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("task_id", task);
        body.put("trigger", trigger);
        body.put("status", status);
        body.put("started_at", started);
        if (finished != null) {
            body.put("finished_at", finished);
        }
        if (output != null) {
            body.put("output", output);
        }
        if (failureReason != null) {
            body.put("failure_reason", failureReason);
        }
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/sched-runs", body, Map.class);
        return resp == null || resp.containsKey("error") ? null : (String) resp.get("run_id");
    }

    @SuppressWarnings("unchecked")
    private String runErr(String task, String trigger, String status, Long started, Long... finished) {
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/sched-runs",
                postRunBody(task, trigger, status, started, finished), Map.class);
        return (String) resp.get("error");
    }

    private static Map<String, Object> postRunBody(String task, String trigger, String status,
                                                   Long started, Long[] finished) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("task_id", task);
        body.put("trigger", trigger);
        body.put("status", status);
        body.put("started_at", started);
        if (finished != null && finished.length > 0) {
            body.put("finished_at", finished[0]);
        }
        return body;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> rt(String task, Integer version, Map<String, Object> patch) {
        Map<String, Object> body = new LinkedHashMap<>(patch);
        body.put("task_id", task);
        body.put("version", version);
        return (Map<String, Object>) rest.postForObject("/scheds/runtime", body, Map.class);
    }

    private String rtErr(String task, Integer version, Map<String, Object> patch) {
        return (String) rt(task, version, patch).get("error");
    }
}

