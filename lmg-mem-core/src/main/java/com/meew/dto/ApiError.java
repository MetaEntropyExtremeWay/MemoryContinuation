package com.meew.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** 统一错误体 {error, dependents?}；dependents 仅 destroy 被依赖阻塞时出现。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(String error, List<String> dependents) {
}
