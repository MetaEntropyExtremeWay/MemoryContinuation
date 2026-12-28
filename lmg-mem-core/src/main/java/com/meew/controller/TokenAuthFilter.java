package com.meew.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * HTTP Bearer 鉴权（可选，缺省关）：LMG_MEM_TOKEN 设了才生效——除
 * /actuator/health（探活免鉴权）外一切端点须带 Authorization: Bearer &lt;同值&gt;，
 * 缺失 / 不符 401，错误体自带修法。未设 = 完全忽略 Authorization 头（本机
 * 直连的零配置形态）——两种形态零代码切换，只动一个 env；服务端校验与
 * 客户端携带用同一个变量名同一个值，一行配置全链生效。
 * 比较走常量时间（MessageDigest.isEqual），不泄露逐字节匹配进度。
 * 排在请求日志过滤器之内（日志在最外层）：401 拒绝同样留 HTTP 观测行。
 */
@Component
@Order(2)
public class TokenAuthFilter extends OncePerRequestFilter {

    /** 服务端期待的 token 字节；null = 鉴权关闭（shouldNotFilter 全放行）。 */
    private final byte[] expected;

    public TokenAuthFilter(@Value("${lmg.mem.token:}") String token) {
        this.expected = (token == null || token.isBlank())
                ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return expected == null || "/actuator/health".equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        String provided = header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
        if (!MessageDigest.isEqual(provided.getBytes(StandardCharsets.UTF_8), expected)) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"error\":\"unauthorized: send header "
                    + "'Authorization: Bearer <token>' with the server's LMG_MEM_TOKEN value\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
