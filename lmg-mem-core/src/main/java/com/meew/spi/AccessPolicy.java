package com.meew.spi;

import java.util.Set;

/**
 * 数据面访问策略扩展点：「当前调用方对哪些 context 有读 / 写权限」的裁决口。
 * core 只定义契约与调用时机（读写路径入口处、定位成功后），不内置任何实现——
 * 单机版缺省装配 {@link AllowAllAccessPolicy}（不裁决，与扩展点引入前行为一致），
 * 托管 / 多租户装配层注册自己的实现 bean 即整体替换缺省（按 key / grant 裁决）。
 * <p>
 * 拒绝方式 = 抛 ForbiddenException（走全局异常处理映射 403）。实现可以依赖但不
 * 应假设调用线程绑定了请求上下文之外的信息——参数即全部输入。
 */
public interface AccessPolicy {

    /**
     * 读路径入口裁决（search / load-context / get 定位后 / 浏览与链查询）。
     *
     * @param contextId 请求作用域起点，或定位到的条目所在 context
     */
    void checkRead(String contextId);

    /**
     * 写路径入口裁决（doc-save / skill-save / destroy / 建帧的父节点 / promote 目标）。
     *
     * @param contextId 写入目标 context
     */
    void checkWrite(String contextId);

    /**
     * 当前调用方可见的 context 集合；空集 = 无过滤约束（不收窄）。
     * 面向链式读的收窄（沿链闭包逐节点过滤）——是否使用、如何解释由实现与装配层决定。
     */
    Set<String> visibleContexts();

    /** 调用侧空值护栏：null / 空白 context 不裁决（交给域校验报 400），只对成形请求裁决。 */
    default void checkReadIfPresent(String contextId) {
        if (contextId != null && !contextId.isBlank()) {
            checkRead(contextId);
        }
    }

    /** 同 {@link #checkReadIfPresent}，写轴。 */
    default void checkWriteIfPresent(String contextId) {
        if (contextId != null && !contextId.isBlank()) {
            checkWrite(contextId);
        }
    }
}
