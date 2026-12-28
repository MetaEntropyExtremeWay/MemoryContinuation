package com.meew.exception;

/**
 * 治理裁决 REVIEW（区别于 DENY 的 outright 拒绝）：动作挂起待人工审核
 * （review_queue），HTTP 仍 403——「未批准 = 不动作」。携 memId 供 api
 * 组合层在业务事务回滚后入队（审批端点见 api/ReviewsController）。
 */
public class ReviewRequiredException extends ForbiddenException {

    private final String memId;

    public ReviewRequiredException(String message, String memId) {
        super(message);
        this.memId = memId;
    }

    public String memId() {
        return memId;
    }
}
