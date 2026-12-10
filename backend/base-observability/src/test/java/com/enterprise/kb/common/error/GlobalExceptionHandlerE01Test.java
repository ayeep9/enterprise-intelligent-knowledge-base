package com.enterprise.kb.common.error;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.GlobalExceptionHandler;
import com.enterprise.kb.rag.redis.RagRedisTimeoutException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-01】全局异常处理器用例（TC-EX01 ~ TC-EX08）。
 *
 * <p>直接用处理器实例做单元断言，不起 Spring 上下文：这些映射规则本身与容器无关，
 * 独立测试更快、更稳定；真正经过 MVC 链路的端到端表现由隔离环境 S1~S6 覆盖。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class GlobalExceptionHandlerE01Test {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        org.slf4j.MDC.remove("traceId");
    }

    @Test
    @DisplayName("TC-EX01 BizException 按统一错误码映射 code / message / detail / path")
    void bizExceptionMapsCodeMessageDetailAndPath() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/kb/1/documents");
        BizException ex = new BizException(ErrorCode.PARAM_ERROR, "文件名为空");
        org.slf4j.MDC.put("traceId", "trace-e01-01");
        try {
            Result<Void> body = handler.handleBizException(ex, request);

            assertThat(body.getCode()).isEqualTo(10001);
            assertThat(body.getMessage()).isEqualTo(ResultCode.PARAM_ERROR.getMessage());
            assertThat(body.getDetail()).isEqualTo("文件名为空");
            assertThat(body.getPath()).isEqualTo("/api/kb/1/documents");
            assertThat(body.getTraceId()).isEqualTo("trace-e01-01");
            assertThat(ErrorCode.currentTraceId()).isEqualTo("trace-e01-01");
        } finally {
            org.slf4j.MDC.remove("traceId");
        }
    }

    @Test
    @DisplayName("TC-EX01b BizException.expose=false 时 detail 不透出（但不影响 code）")
    void bizExceptionHidesDetailWhenNotExposed() {
        BizException ex = BizException.hidden(ErrorCode.STORAGE_ERROR, "bucket=kb-documents, endpoint=10.0.0.7");

        Result<Void> body = handler.handleBizException(ex, new MockHttpServletRequest("GET", "/api/doc"));

        assertThat(body.getCode()).isEqualTo(10005);
        assertThat(body.getDetail()).isNull();
        assertThat(body.getMessage()).isEqualTo(ResultCode.STORAGE_ERROR.getMessage());
    }

    @Test
    @DisplayName("TC-EX02 参数绑定校验失败 → 10001，message 含字段错误文案")
    void bindExceptionMapsToParamError() {
        BeanPropertyBindingResult binding = new BeanPropertyBindingResult(new Object(), "queryRequest");
        binding.addError(new FieldError("queryRequest", "query", "查询内容不能为空"));
        binding.addError(new FieldError("queryRequest", "topK", "topK 最小为 1"));
        BindException ex = new BindException(binding);

        Result<Void> body = handler.handleBindException(ex);

        assertThat(body.getCode()).isEqualTo(10001);
        assertThat(body.getMessage()).contains("查询内容不能为空").contains("topK 最小为 1");
    }

    @Test
    @DisplayName("TC-EX03 不支持的 Content-Type → 10002（沿用既有码值与文案）")
    void mediaTypeNotSupportedKeepsLegacyCode() {
        HttpMediaTypeNotSupportedException ex =
                new HttpMediaTypeNotSupportedException(MediaType.TEXT_PLAIN, java.util.List.of(MediaType.APPLICATION_JSON));

        Result<Void> body = handler.handleMediaTypeNotSupported(ex);

        assertThat(body.getCode()).isEqualTo(10002);
        assertThat(body.getMessage()).isEqualTo(ResultCode.SYSTEM_ERROR.getMessage());
    }

    @Test
    @DisplayName("TC-EX04 方法不支持 / 缺参 / 类型不符 → 各自的客户端错误码")
    void clientSideErrorsKeepLegacyCodes() {
        assertThat(handler.handleMethodNotSupported(
                new HttpRequestMethodNotSupportedException("GET")).getCode()).isEqualTo(10004);

        assertThat(handler.handleMissingParameter(
                new MissingServletRequestParameterException("kbId", "Long")).getCode()).isEqualTo(10001);

        MethodArgumentTypeMismatchException mismatch = new MethodArgumentTypeMismatchException(
                "abc", Long.class, "kbId", null, new NumberFormatException("For input string: abc"));
        assertThat(handler.handleTypeMismatch(mismatch).getCode()).isEqualTo(10001);
    }

    @Test
    @DisplayName("TC-EX05 匿名访问受保护资源 / 认证失败 → 20001")
    void authenticationFailuresMapToUnauthorized() {
        SecurityContextHolder.clearContext();
        assertThat(handler.handleAccessDenied(new AccessDeniedException("denied")).getCode())
                .isEqualTo(20001);

        assertThat(handler.handleAuthentication(new BadCredentialsException("bad token")).getCode())
                .isEqualTo(20001);
    }

    @Test
    @DisplayName("TC-EX06 Redis 超时 → 50001 且 retryable=true，detail 带超时摘要")
    void redisTimeoutMapsToRetryableDependencyTimeout() {
        RagRedisTimeoutException ex = new RagRedisTimeoutException("read", "kb:rag:cache:layer:x", 300L);

        Result<Void> body = handler.handleDependencyTimeout(ex);

        assertThat(body.getCode()).isEqualTo(ErrorCode.DEPENDENCY_TIMEOUT.code()).isEqualTo(50001);
        assertThat(ErrorCode.DEPENDENCY_TIMEOUT.retryable()).isTrue();
        assertThat(body.getMessage()).isEqualTo("依赖服务响应超时，请稍后重试");
        assertThat(body.getDetail()).contains("Redis 操作超时");
    }

    @Test
    @DisplayName("TC-EX07 未预期 RuntimeException → 10002，响应体不含堆栈与内部信息")
    void unexpectedExceptionHidesStack() throws Exception {
        Result<Void> body = handler.handleException(new IllegalStateException("boom at com.enterprise.Secret"));

        assertThat(body.getCode()).isEqualTo(10002);
        assertThat(body.getMessage()).isEqualTo(ResultCode.SYSTEM_ERROR.getMessage());
        assertThat(body.getDetail()).isNull();
        assertThat(body.getPath()).isNull();

        String json = objectMapper.writeValueAsString(body);
        assertThat(json).doesNotContain("boom").doesNotContain("IllegalStateException")
                .doesNotContain("stack").doesNotContain("Secret");
        assertThat(json).contains("\"code\":10002").contains("\"message\"");
    }

    @Test
    @DisplayName("TC-EX08 未知错误码反查 → 兜底 SYSTEM_ERROR；历史 ResultCode 反查保持一致")
    void unknownCodeFallsBackToSystemError() {
        assertThat(ErrorCode.fromCode(999_999)).isEqualTo(ErrorCode.SYSTEM_ERROR);
        assertThat(ErrorCode.fromCode(20001)).isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThat(ErrorCode.fromResultCode(ResultCode.PARAM_ERROR)).isEqualTo(ErrorCode.PARAM_ERROR);
        assertThat(ErrorCode.fromResultCode(null)).isEqualTo(ErrorCode.SYSTEM_ERROR);

        assertThat(ErrorCode.error(null, null, null)).containsEntry("code", 10002);
    }
}
