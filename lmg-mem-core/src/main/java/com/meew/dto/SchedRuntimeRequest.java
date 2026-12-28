package com.meew.dto;

import java.util.List;

/**
 * POST /scheds/runtime 请求体（调度核运行时键补丁——version CAS）。全部补丁字段可选，
 * 但至少给一个；未给的字段不动。外部写面（skill-save）对同一组键只读保留，双面不串。
 *
 * <p>status 走服务端迁移合法表（armed→fired→running→done/failed、周期收尾回 armed、
 * 对账悬空停跑 armed→suspended / 恢复续跑 suspended→armed）；locked_by / lock_heartbeat
 * 是租约获取与心跳；release_lease=true 摘除两键（释放租约）；calls_delta / wins_delta
 * 是增量（服务端 +=，免调用方读改写）；events 追加滚动截尾。</p>
 */
public record SchedRuntimeRequest(
        String task_id,
        Integer version,
        Long next_fire,
        String status,
        String locked_by,
        Long lock_heartbeat,
        Boolean release_lease,
        Integer calls_delta,
        Integer wins_delta,
        List<Event> events) {

    /** 滚动事件（code 必填、at 必填 epoch ms、detail 可选）。 */
    public record Event(String code, Long at, String detail) {
    }
}
