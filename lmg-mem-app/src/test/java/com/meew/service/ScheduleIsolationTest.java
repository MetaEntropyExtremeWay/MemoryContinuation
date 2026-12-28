package com.meew.service;

import com.meew.repository.LifecycleRepository;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 定时任务隔离面集成测试：任务条目不进任何自动注入面（search / load-context
 * 双路排除——管理查询走 /scheds）；衰减 GC 的 armed 豁免（候选谓词在仓库层，
 * armed 不进候选；project 层 funcall 参与用进废退——挂起任务跌破阈照常销毁）；
 * deadline 到期无条件收尸（含 armed）连带执行历史清行 + 依赖边摘除。
 * 类内 zq- 前缀隔离（共享测试库纪律）。
 */
public class ScheduleIsolationTest extends LifecycleHarness {

    @SuppressWarnings("unchecked")
    private String task(String ctx, String name, String doc, String value, Map<String, Object> meta) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("context_id", ctx);
        body.put("kind", "funcall");
        body.put("name", name);
        body.put("doc", doc);
        body.put("value", value);
        body.put("meta", meta);
        Map<String, Object> resp = (Map<String, Object>) rest.postForObject("/memories/skill-save", body, Map.class);
        assertThat(resp).doesNotContainKey("error");
        return (String) resp.get("mem_id");
    }

    private static Map<String, Object> every(long seconds, Object... kv) {
        Map<String, Object> meta = new LinkedHashMap<>();
        Map<String, Object> sch = new LinkedHashMap<>();
        sch.put("type", "every");
        sch.put("every", seconds);
        meta.put("schedule", sch);
        for (int i = 0; i < kv.length; i += 2) {
            meta.put((String) kv[i], kv[i + 1]);
        }
        return meta;
    }

    @Test
    @SuppressWarnings("unchecked")
    void tasksExcludedFromSearchAndLoadContext() {
        ctx("/sc-i1", null, "project"); // 独立链：恒注入区只有本测试的行（挂在 /root 下会被遗留的 root 行挤出区宽）
        String normal = rec("/sc-i1", "zq-norm", "zqisolate daily note about nothing", null, null);
        String taskMem = task("/sc-i1", "zq-task", "zqisolate scheduled task body",
                "(intent \"zqisolate nightly\")", every(600));

        // 同词面：普通条目可检，任务条目不出现在检索面（词面交叠时 exclusion 可观察）
        Map<String, Object> search = rest.getForObject(
                "/memories/search?q={q}&context_id={c}", Map.class, "zqisolate", "/sc-i1");
        List<String> found = ((List<Map<String, Object>>) search.get("results")).stream()
                .map(r -> (String) r.get("mem_id")).toList();
        assertThat(found).contains(normal).doesNotContain(taskMem);

        // 双区响应：normal（is@project 层）归恒注入区；任务条目（funcall）任何区不进
        Map<String, Object> loaded = rest.getForObject(
                "/memories/load-context?context_id={c}", Map.class, "/sc-i1");
        List<String> res = ((List<Map<String, Object>>) loaded.get("results")).stream()
                .map(r -> (String) r.get("mem_id")).toList();
        assertThat(res).doesNotContain(normal, taskMem);
        List<String> amb = ((List<Map<String, Object>>) loaded.get("ambient")).stream()
                .map(r -> (String) r.get("mem_id")).toList();
        assertThat(amb).contains(normal).doesNotContain(taskMem);

        // 排除是注入面的排除，不是存储面：doc 面仍可读（/get?facet=doc——管理面 / 调度核对账口径）
        assertThat(itemMeta(taskMem)).containsKey("schedule");
    }

    @Test
    @SuppressWarnings("unchecked")
    void armedExemptFromGcButSuspendedParticipates() {
        ctx("/sc-i2", "/root", "project");
        String armed = task("/sc-i2", "zq-armed", "armed gc probe", "(intent \"x\")", every(600));
        bump(armed, 0.005);

        String suspended = task("/sc-i2", "zq-susp", "suspended gc probe", "(intent \"x\")", every(600));
        Map<String, Object> upd = new LinkedHashMap<>();
        upd.put("context_id", "/sc-i2");
        upd.put("kind", "funcall");
        upd.put("name", "zq-susp");
        upd.put("doc", "suspended gc probe");
        upd.put("meta", every(600, "status", "suspended"));
        assertThat((Map<String, Object>) rest.postForObject("/memories/skill-save", upd, Map.class))
                .doesNotContainKey("error");
        assertThat(itemMeta(suspended).get("status")).isEqualTo("suspended");
        bump(suspended, 0.005);

        // 豁免判别（仓库层直调，project/funcall 参与格）：布防豁免、挂起照常候选
        List<String> candidates = new LifecycleRepository(db)
                .expungeCandidates("project", "funcall", 0.6, 0.01).stream()
                .map(c -> (String) c.get("mem_id")).toList();
        assertThat(candidates).contains(suspended).doesNotContain(armed);

        // sweep 全链（缺省配置）：布防豁免存活；挂起跌破阈参与用进废退（旧 kind 豁免已退役）
        lifecycle.sweep();
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, armed).get("status"))
                .as("布防任务豁免：衰减 GC 不动").isEqualTo("active");
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, suspended).get("status"))
                .as("挂起任务参与用进废退：跌破阈销毁").isEqualTo("destroyed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deadlineReapsUnconditionallyAndCleansUp() {
        ctx("/sc-i3", "/root", "project");
        rec("/sc-i3", "zq-skill", "reap probe skill", "(define (zq-skill x) x)", null); // 被引用技能（任务 funcall 指向它；行本身不再断言）
        String dead = task("/sc-i3", "zq-dead", "expired task", "(funcall 'zq-skill)",
                every(3600, "deadline", now() - 1000)); // 已过期的正数 epoch-ms：写面放行，收尸面收走
        String alive = task("/sc-i3", "zq-alive", "live task", "(intent \"x\")",
                every(3600, "deadline", now() + 10 * DAY));

        // 执行历史先就位——收尸必须连坐清掉（治理流先清 runs 再放行销毁；依赖边写面在 meta.links）
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("task_id", dead);
        run.put("trigger", "scheduled");
        run.put("status", "ok");
        run.put("started_at", now() - 5000);
        run.put("finished_at", now() - 4000);
        assertThat((Map<String, Object>) rest.postForObject("/sched-runs", run, Map.class))
                .doesNotContainKey("error");
        assertThat(db.queryForObject("SELECT count(*) FROM sched_run WHERE task_id = ?", Integer.class, dead))
                .isEqualTo(1);

        lifecycle.sweep();

        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, dead).get("status"))
                .isEqualTo("destroyed"); // 无条件收尸：armed 到期也死，不问活跃度
        assertThat(db.queryForObject("SELECT count(*) FROM sched_run WHERE task_id = ?", Integer.class, dead))
                .isZero();
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, alive).get("status"))
                .isEqualTo("active"); // 未到期不动
    }
}

