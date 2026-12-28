package com.meew.controller;

import com.meew.dto.CloseoutClaimResponse;
import com.meew.dto.CloseoutDoneRequest;
import com.meew.dto.CloseoutEnqueueRequest;
import com.meew.dto.CloseoutEventResponse;
import com.meew.dto.CloseoutResultResponse;
import com.meew.exception.BadRequestException;
import com.meew.service.CloseoutEventService;
import com.meew.spi.AccessPolicy;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * /lifecycle/closeout-events 端点族：会话收尾异步化的队列面——退出侧入队
 * （一发即走）、常驻 worker claim+租约消费与落定、下会话启动回放取走
 * （take 语义一次一回放）。职责仅 HTTP ↔ 领域层的参数搬运；状态机、租约
 * 校验、project 派生在 CloseoutEventService。
 *
 * <p>访问面：入队按 context 写权限裁决（与 session-evaluated 同口径——事件
 * 落在具体会话头上）；claim / done / last-result 不带 context 维度，走
 * unevaluated-sessions 同款内部消费 / 读面（不另设 scope 裁决）。
 */
@RestController
@RequestMapping("/lifecycle/closeout-events")
public class CloseoutEventController {

    private final CloseoutEventService events;
    private final AccessPolicy access;

    public CloseoutEventController(CloseoutEventService events, AccessPolicy access) {
        this.events = events;
        this.access = access;
    }

    /** 入队（退出侧收尾回调调用）：context 须 session 层；payload 客户端态快照不透明透传。 */
    @PostMapping
    public CloseoutEventResponse enqueue(@RequestBody(required = false) CloseoutEnqueueRequest req) {
        String contextId = req == null ? null : req.context_id();
        access.checkWriteIfPresent(contextId);
        return CloseoutEventResponse.from(events.enqueue(contextId, req == null ? null : req.payload()));
    }

    /** 领走一条（FIFO + 租约回收重投）；队空返回 204。lease_ms 缺省 10 分钟、上限 1 小时；
     *  claimer = 消费者标识（多实例排查面，可选）；shard_index + shard_count 两参同传
     *  （可选，缺省全局 FIFO）= 分片消费——只领本片行，同 project 恒同片、片内入队序，
     *  N 片并行时同 project 天然串行（片号归属服务端哈希定，见 CloseoutEventService）。 */
    @GetMapping("/next")
    public ResponseEntity<CloseoutClaimResponse> next(@RequestParam(required = false) Long lease_ms,
                                                      @RequestParam(required = false) String claimer,
                                                      @RequestParam(required = false) Integer shard_index,
                                                      @RequestParam(required = false) Integer shard_count) {
        CloseoutEventService.Claimed c = events.claim(lease_ms, claimer, shard_index, shard_count);
        return c == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(CloseoutClaimResponse.from(c));
    }

    /** 落定（worker 消费完成后）：仅 claimed 态可落定；failed=true → 消费端异常终态。 */
    @PostMapping("/{id}/done")
    public ResponseEntity<Void> done(@PathVariable long id,
                                     @RequestBody(required = false) CloseoutDoneRequest req) {
        if (id < 1) {
            throw new BadRequestException("event id must be positive");
        }
        events.markDone(id, req != null && Boolean.TRUE.equals(req.failed()),
                req == null ? null : req.result());
        return ResponseEntity.ok().build();
    }

    /** 回放取走（下会话启动调用，take 语义——一次一回放）：未回放的终态行按
     *  consumed_at 升序；project 过滤可选（不传 = 全部）。 */
    @GetMapping("/last-result")
    public List<CloseoutResultResponse> lastResult(@RequestParam(required = false) String project) {
        return events.takeResults(project == null || project.isBlank() ? null : project).stream()
                .map(CloseoutResultResponse::from).toList();
    }
}
