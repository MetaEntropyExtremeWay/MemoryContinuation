package com.meew.service.schedule;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meew.repository.MemoryRepository;
import com.meew.repository.SchedRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 调度依赖边与销毁收尾：任务 meta.links 的技能 / flow 引用登记，以及任务销毁时清 run 行。
 *
 * 写面同事务调用；只读写依赖边与执行历史，不碰任务定义/运行时补丁。
 */
@Service
public class ScheduleEdgeService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleEdgeService.class);
    private static final TypeReference<Map<String, Object>> META_TYPE = new TypeReference<>() {};

    private final MemoryRepository mems;
    private final SchedRunRepository runs;
    private final ObjectMapper json;
    private final ScheduleDefinitionPolicy definition;

    public ScheduleEdgeService(MemoryRepository mems, SchedRunRepository runs, ObjectMapper json,
                               ScheduleDefinitionPolicy definition) {
        this.mems = mems;
        this.runs = runs;
        this.json = json;
        this.definition = definition;
    }

    /** 任务写成功后登记依赖边（任务自身 meta.links = [被引用技能 / flow]——换绑即整组
     *  重写；改意图态摘键无残留）。与写面同事务。 */
    public void maintainEdges(String taskMemId, String contextId, String effectiveValue) {
        String flow = ScheduleDefinitionPolicy.referencedFlow(effectiveValue);
        if (flow != null) {
            List<Map<String, Object>> rows = definition.resolveFlow(contextId, flow);
            if (rows.isEmpty()) {
                log.warn("flow {} vanished between validation and edge registration for task {}", flow, taskMemId);
                return;
            }
            mems.setDependencyLinks(taskMemId, (String) rows.get(0).get("mem_id"));
            return;
        }
        String skill = ScheduleDefinitionPolicy.referencedSkill(effectiveValue);
        if (skill == null) {
            mems.removeDependencyLinks(taskMemId);
            return;
        }
        List<Map<String, Object>> rows = definition.resolveSkill(contextId, skill);
        if (rows.isEmpty()) {
            // 校验刚过又查空 = 同事务内竞态删除：保留旧边留痕（对账侧悬空停跑兜底）
            log.warn("skill {} vanished between validation and edge registration for task {}", skill, taskMemId);
            return;
        }
        mems.setDependencyLinks(taskMemId, (String) rows.get(0).get("mem_id"));
    }

    /** 任务条目销毁收尾（显式 destroy 与 deadline 收尸共用）：非任务无操作；执行历史清行。 */
    public void onTaskDestroyed(String memId) {
        List<Map<String, Object>> rows = mems.itemRowById(memId);
        if (rows.isEmpty() || !definition.isTask(fromJson((String) rows.get(0).get("meta_json")))) {
            return;
        }
        runs.deleteByTask(memId);
    }

    private Map<String, Object> fromJson(String s) {
        try {
            return json.readValue(s == null ? "{}" : s, META_TYPE);
        } catch (Exception e) {
            throw new IllegalStateException("stored meta is not valid JSON", e);
        }
    }
}
