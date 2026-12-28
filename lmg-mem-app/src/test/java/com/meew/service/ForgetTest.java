package com.meew.service;

import com.meew.repository.ContextRepository;
import com.meew.repository.MemoryRepository;
import com.meew.repository.OutboxRepository;
import com.meew.repository.SchedRunRepository;
import com.meew.config.ScheduleProperties;
import com.meew.service.policy.LifecyclePolicy;
import com.meew.service.policy.MemView;
import com.meew.service.policy.PolicyParams;
import com.meew.service.memory.MemoryQueryService;
import com.meew.service.memory.MemoryWriteService;
import com.meew.service.schedule.ScheduleDefinitionPolicy;
import com.meew.service.schedule.ScheduleEdgeService;
import com.meew.service.schedule.ScheduleListView;
import com.meew.service.schedule.ScheduleRuntimeService;
import com.meew.exception.ForbiddenException;
import com.meew.spi.AccessPolicy;
import com.meew.spi.AllowAllAccessPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 遗忘权治理族：destroy 前 decideForget 裁决，DENY → ForbiddenException（HTTP 缺省
 * 策略放行——见 write/DestroyTest；此处直构 MemoryService 挂否决策略验 403 语义）。
 * 另钉销毁的写权裁决位置：定位到行之后、按命中行所在的 context 裁决（不看请求里的 context_id）。
 */
public class ForgetTest extends LifecycleHarness {

    @Autowired
    LifecyclePolicy lifecyclePolicy; // 装配缺省策略（放行）：只换访问策略时用它

    /** 直构 MemoryService 并挂上给定策略；写服务的依赖全用本类持有的库对象手工装配。 */
    private MemoryService serviceWith(LifecyclePolicy lifecycle, AccessPolicy access) {
        ScheduleDefinitionPolicy definition =
                new ScheduleDefinitionPolicy(new MemoryRepository(db), new ContextRepository(db), json);
        return new MemoryService(
                new MemoryWriteService(new ContextRepository(db), new MemoryRepository(db),
                        new OutboxRepository(db), json, lifecycle,
                        new ScheduleService(
                                new ScheduleListView(new MemoryRepository(db), json),
                                definition,
                                new ScheduleRuntimeService(new MemoryRepository(db), new SchedRunRepository(db),
                                        json, new ScheduleProperties(null, null), definition),
                                new ScheduleEdgeService(new MemoryRepository(db), new SchedRunRepository(db), json,
                                        definition)),
                        new AuditService(db)),
                new MemoryQueryService(new ContextRepository(db), new MemoryRepository(db), json),
                access);
    }

    @Test
    void destroyBlockedByPolicyDeny() {
        ctx("/lc-w1", "/root", "session");
        String id = rec("/lc-w1", "lc-w1", "forget veto probe", null, null);

        LifecyclePolicy denyForget = new LifecyclePolicy() {
            @Override public LifecyclePolicy.Decision decidePromotion(MemView mem, String fromLayer, String toLayer) {
                return LifecyclePolicy.Decision.ALLOW;
            }
            @Override public LifecyclePolicy.Decision decideExpunge(MemView mem, String layer) {
                return LifecyclePolicy.Decision.ALLOW;
            }
            @Override public LifecyclePolicy.Decision decideForget(MemView mem) {
                return LifecyclePolicy.Decision.DENY;
            }
            @Override public PolicyParams params(String layer) {
                return new PolicyParams(null, null, null, null, null, null);
            }
        };
        MemoryService svc = serviceWith(denyForget, new AllowAllAccessPolicy());
        assertThatThrownBy(() -> svc.destroy(id, null, null, null))
                .isInstanceOf(ForbiddenException.class);
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, id).get("status"))
                .isEqualTo("active");
    }

    @Test
    void destroyChecksWritePermissionOnTheRowContext() {
        // 按 id 定位的请求可以不带 context_id，按名定位的行可能在祖先层：访问策略收到的必须是
        // 命中行所在的 context，拒绝则行不动
        ctx("/lc-w3", "/root", "project");
        ctx("/lc-w3/s", "/lc-w3", "session");
        String projectRow = rec("/lc-w3", "lc-w3-fact", "project layer row", null, null);
        List<String> asked = new ArrayList<>();
        AccessPolicy denyProject = new AccessPolicy() {
            @Override public void checkRead(String contextId) { }
            @Override public void checkWrite(String contextId) {
                asked.add(contextId);
                if ("/lc-w3".equals(contextId)) {
                    throw new ForbiddenException("no write grant on context: " + contextId);
                }
            }
            @Override public Set<String> visibleContexts() {
                return Set.of();
            }
        };
        MemoryService svc = serviceWith(lifecyclePolicy, denyProject);

        assertThatThrownBy(() -> svc.destroy(projectRow, null, null, null)) // 按 id
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.destroy(null, "/lc-w3/s", "lc-w3-fact", null)) // 按名：行在祖先 project 层
                .isInstanceOf(ForbiddenException.class);

        assertThat(asked).as("裁决打在行所在的 project 上，不是请求里的会话").containsOnly("/lc-w3");
        assertThat(rest.getForObject("/memories/get?mem_id={m}&facet=doc", Map.class, projectRow).get("status"))
                .isEqualTo("active");
    }
}
