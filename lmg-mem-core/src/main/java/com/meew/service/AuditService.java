package com.meew.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 审计统一落库：写入 / 检索（范围 + 数量，不记原文）/ 销毁 /
 * body 取回全量留痕，事件见调用方注释。insert 刻意不进业务事务——由
 * api 组合层在业务事务之外调用（autocommit 即时提交），失败 / 拒绝路径
 * 的留痕不随业务回滚被吞（function miss 审计的既有教训，泛化到全端点）。
 * 调用方来源 = src 查询参数（网关转发层对全部 mem 流量统一追加调用方
 * 标签，见 currentSource；直连 / 后台线程无请求上下文则 NULL）。
 * 列表查询端点属管理插件形态，不设。
 */
@Service
public class AuditService {

    private final JdbcTemplate jdbc;

    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** hit=操作是否生效（写入成功 / 检索有结果 / 销毁通过）；hits=计数（检索=结果数；
     *  域清单清账=剥后剩余行数；其余事件 null）。 */
    public void insert(String event, String memId, String contextId, String name,
                       String kind, boolean hit, Integer hits) {
        jdbc.update("""
                INSERT INTO audit_log (event, mem_id, context_id, name, kind, hit, hits, source, created_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, event, memId, contextId, name, kind, hit, hits, currentSource(),
                System.currentTimeMillis());
    }

    /** 调用方来源标签：src 查询参数（网关转发层追加，如 daemon / sched /
     *  gw / mcp:<名> / hook:*）。空白视同未带；超长截断到列宽；非请求
     *  线程（后台路径）无请求上下文，返回 NULL。 */
    private static String currentSource() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            String src = attrs.getRequest().getParameter("src");
            if (src != null) {
                src = src.trim();
                if (!src.isEmpty()) {
                    return src.length() > 64 ? src.substring(0, 64) : src;
                }
            }
        }
        return null;
    }
}
