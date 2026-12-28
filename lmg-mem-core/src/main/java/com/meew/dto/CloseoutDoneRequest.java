package com.meew.dto;

import java.util.Map;

/** POST /lifecycle/closeout-events/{id}/done 体：failed=true → 消费端异常终态
 *  （result 携错误摘要）；result = 消费结果（计数 / 错误信息，回放面消费）。 */
public record CloseoutDoneRequest(Boolean failed, Map<String, Object> result) {}
