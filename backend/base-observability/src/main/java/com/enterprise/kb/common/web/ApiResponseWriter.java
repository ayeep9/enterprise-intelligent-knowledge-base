package com.enterprise.kb.common.web;

import com.enterprise.kb.common.api.Result;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 直接向响应流写统一响应体的工具。
 *
 * <p>使用场景：Spring Security 的过滤器/处理器发生在 DispatcherServlet 之前，
 * 无法走 {@code @RestControllerAdvice}，因此需要手工写出 JSON，
 * 以保证「无论在哪一层失败，前端拿到的都是同一种响应结构」。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
@RequiredArgsConstructor
public class ApiResponseWriter {

    private final ObjectMapper objectMapper;

    /**
     * 写出统一响应体，HTTP 状态码固定 200。
     *
     * @param response HTTP 响应
     * @param body     统一响应体
     * @throws IOException 写出失败
     */
    public void write(HttpServletResponse response, Result<?> body) throws IOException {
        write(response, body, HttpServletResponse.SC_OK);
    }

    /**
     * 写出统一响应体，并指定 HTTP 状态码。
     *
     * <p>绝大多数场景应使用默认的 200：项目约定"业务结果看 code，HTTP 一律 200"。
     * 唯一需要指定状态码的是<b>限流</b>（429）——限流必须对网关、监控与客户端重试策略可见，
     * 若也返回 200，线上"正在被限流"这件事在监控上完全不可观测。</p>
     *
     * @param response   HTTP 响应
     * @param body       统一响应体
     * @param httpStatus HTTP 状态码
     * @throws IOException 写出失败
     */
    public void write(HttpServletResponse response, Result<?> body, int httpStatus) throws IOException {
        response.setStatus(httpStatus);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
