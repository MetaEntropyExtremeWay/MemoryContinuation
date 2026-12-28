package com.meew.dto;

/** POST /scheds/runtime 响应：补丁落地后的新 version（调用方链式续用做下一次 CAS）。 */
public record SchedRuntimeResponse(Integer version) {
}
