package com.meew.dto;

import java.util.List;

/**
 * load-context 响应：双区不相交分割（按构造保证，无去重开销）。
 *
 * results：资源面（注入面的「近期活跃」区）——链上 defn / funcall 技能 +
 * is@session 会话工作记忆，客户端 topk 截断（缺省 8）。
 *
 * ambient：恒注入区——链上 is@非 session 层（project / root / 自定义稳定层）
 * 的「当前项目稳定约定与背景」，服务端 ambient-topk 截断（缺省见配置、0 = 关）；
 * deprecated / superseded 行整区排除（失效约定不注入）。ambient-topk 缺省走
 * 服务端配置、请求可选覆盖（区宽客户端可设）。
 *
 * 行形状复用 {@link SearchResponse.SearchHitResponse}（白名单 / meta 派生字段
 * 同一契约；无 query 语义 evidence / matched 恒缺省）。旧响应的 degraded /
 * domains 字段不出现（degraded 是 search 三路降级读数，load-context 无此面；
 * domains 是 search 独有附带块）。
 */
public record LoadContextResponse(List<SearchResponse.SearchHitResponse> results,
                                  List<SearchResponse.SearchHitResponse> ambient) {}
