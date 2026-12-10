package com.enterprise.kb.common.exception;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.log.StructLogHelper;
import com.enterprise.kb.rag.redis.RagRedisTimeoutException;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.common.storage.StorageException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import jakarta.servlet.http.HttpServletRequest;

import java.util.stream.Collectors;

/**
 * 全局异常处理器。
 *
 * <p>目标：接口永不向前端抛出堆栈信息，任何异常都转换为统一的 {@link Result} 结构，
 * 同时保证服务端日志保留完整堆栈与 traceId。HTTP 状态码一律返回 200，
 * 由响应体中的 {@code code} 区分业务结果（前后端约定）。</p>
 *
 * <p><b>业务异常与系统异常的区分（阶段8 明确化）</b>：</p>
 * <ul>
 *     <li><b>业务异常</b>（{@link BusinessException}、参数校验、鉴权失败）：可预期，
 *         属于"用户输入或权限的问题"，日志记 <b>warn</b> 且<b>不打堆栈</b>——
 *         打堆栈只会把日志淹没在无意义的栈里，真正的故障反而看不见；</li>
 *     <li><b>系统异常</b>（存储、缓存、数据库、未预期异常）：属于"服务端的问题"，
 *         日志记 <b>error + 完整堆栈</b>，但对外只给统一友好提示，不泄漏内部细节。</li>
 * </ul>
 * <p>判据很简单：<b>同一条日志是"某个用户用错了"还是"我们坏了"</b>。
 * 前者不该触发告警，后者必须能一眼定位。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@RestControllerAdvice(basePackages = "com.enterprise.kb")
public class GlobalExceptionHandler {

    /** 参数校验 detail 最多返回的字段错误数（避免响应体膨胀） */
    private static final int MAX_DETAIL_ERRORS = 3;

    /**
     * 【E-10】结构化日志出口。
     *
     * <p>字段注入而非构造器注入：本类无构造器、存量用例直接实例化校验返回体，
     * 加构造参数会破坏兼容性；为 null（单测/未装配）时自动走原生日志。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private StructLogHelper structLog;


    /**
     * 业务异常：可预期，记录 warn 不打印堆栈。
     *
     * @param ex 业务异常
     * @return 统一失败响应
     */
    @ExceptionHandler(BusinessException.class)
    public Result<Void> handleBusinessException(BusinessException ex) {
        log.warn("业务异常 | code={} | message={}", ex.getCode(), ex.getMessage());
        return Result.fail(ex.getCode(), ex.getMessage());
    }

    /**
     * 【E-01】统一错误码业务异常。
     *
     * <p>与 {@link BusinessException} 并存：新代码用 {@link BizException}（带可重试性、
     * 带"detail 是否可透出"），老代码继续走上面的分支，避免 300+ 处调用点大改。</p>
     *
     * @param ex      业务异常
     * @param request 当前请求（用于回填 path）
     * @return 统一失败响应
     */
    @ExceptionHandler(BizException.class)
    public Result<Void> handleBizException(BizException ex, HttpServletRequest request) {
        ErrorCode errorCode = ex.getErrorCode();
        String path = request == null ? null : request.getRequestURI();
        String detail = ex.isExpose() ? ex.getDetail() : null;
        if (structLog != null && structLog.isOn()) {
            // 【E-10】开启时输出结构化日志；关闭时 helper 内部降级为原生日志（只打 message）
            structLog.entry(log)
                    .message("业务异常(E-01)")
                    .errorCode(errorCode)
                    .path(path)
                    .putExtra("retryable", errorCode.retryable())
                    .putExtra("detail", detail)
                    .warn();
        } else {
            log.warn("业务异常(E-01) | code={} | retryable={} | detail={} | path={}",
                    errorCode.code(), errorCode.retryable(), detail, path);
        }
        return Result.fail(errorCode, detail, path);
    }

    /**
     * 【E-01】表单/查询参数绑定校验失败（非 {@code @RequestBody} 场景）。
     *
     * <p>此前该分支落到兜底，被报成 10002 系统错误，误导前端判断。
     * 现与请求体校验统一为 10001，detail 只取前 3 个字段错误，避免响应体膨胀。</p>
     *
     * @param ex 绑定异常
     * @return 统一失败响应
     */
    @ExceptionHandler(BindException.class)
    public Result<Void> handleBindException(BindException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .limit(MAX_DETAIL_ERRORS)
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining("；"));
        if (message.isBlank()) {
            message = ResultCode.PARAM_ERROR.getMessage();
        }
        log.warn("参数校验失败(参数绑定) | message={}", message);
        return Result.fail(ResultCode.PARAM_ERROR, message);
    }

    /**
     * 【E-01】不支持的 Content-Type。
     *
     * <p>沿用既有码值 10002（历史行为就是落到兜底返回 10002，前端与存量用例均按此断言），
     * 但补一条可辨识的 WARN 日志——否则线上看到 10002 根本分不清"代码崩了"还是"客户端传错类型"。</p>
     *
     * @param ex 异常
     * @return 统一失败响应
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public Result<Void> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex) {
        log.warn("请求媒体类型不支持 | contentType={} | supported={}",
                ex.getContentType(), ex.getSupportedMediaTypes());
        return Result.fail(ResultCode.SYSTEM_ERROR);
    }

    /**
     * 【E-01】认证失败（Spring Security 认证链抛出，例如令牌解析失败）。
     *
     * <p>此前落到兜底返回 10002。认证失败必须回 20001，否则前端不会引导用户重新登录。</p>
     *
     * @param ex 认证异常
     * @return 统一失败响应
     */
    @ExceptionHandler(AuthenticationException.class)
    public Result<Void> handleAuthentication(AuthenticationException ex) {
        log.warn("认证失败 | type={} | message={}", ex.getClass().getSimpleName(), ex.getMessage());
        return Result.fail(ResultCode.UNAUTHORIZED);
    }

    /**
     * 【E-01】依赖（Redis）超时。
     *
     * <p>P3-23 起 Redis 全链路有统一超时，超时异常此前落到兜底返回 10002，
     * 语义上被误报成"我们坏了"，客户端也不敢重试。现返回 50001 + retryable=true，
     * 日志按 WARN 处理（超时是"慢"不是"崩"，不该触发 ERROR 告警风暴）。</p>
     *
     * @param ex 超时异常
     * @return 统一失败响应
     */
    @ExceptionHandler(RagRedisTimeoutException.class)
    public Result<Void> handleDependencyTimeout(RagRedisTimeoutException ex) {
        log.warn("依赖超时 | type={} | message={}", ex.getClass().getSimpleName(), ex.getMessage());
        return Result.fail(ErrorCode.DEPENDENCY_TIMEOUT, ex.getMessage(), null);
    }

    /**
     * {@code @RequestBody} 参数校验失败（@Valid 触发）。
     *
     * @param ex 校验异常
     * @return 统一失败响应，message 汇总所有字段错误
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Void> handleMethodArgumentNotValid(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining("；"));
        if (message.isBlank()) {
            message = ResultCode.PARAM_ERROR.getMessage();
        }
        log.warn("参数校验失败(请求体) | message={}", message);
        return Result.fail(ResultCode.PARAM_ERROR, message);
    }

    /**
     * 方法级参数校验失败（{@code @Validated} + 方法参数约束触发）。
     *
     * @param ex 校验异常
     * @return 统一失败响应
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public Result<Void> handleConstraintViolation(ConstraintViolationException ex) {
        String message = ex.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.joining("；"));
        if (message.isBlank()) {
            message = ResultCode.PARAM_ERROR.getMessage();
        }
        log.warn("参数校验失败(方法参数) | message={}", message);
        return Result.fail(ResultCode.PARAM_ERROR, message);
    }

    /**
     * 缺少必填的请求参数（{@code @RequestParam(required = true)} 未传）。
     *
     * <p>注意：这属于"参数问题"而非"系统故障"，必须返回 10001，
     * 否则前端会收到误导性的系统错误码。</p>
     *
     * @param ex 异常
     * @return 统一失败响应
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result<Void> handleMissingParameter(MissingServletRequestParameterException ex) {
        log.warn("缺少必填参数 | parameter={}", ex.getParameterName());
        return Result.fail(ResultCode.PARAM_ERROR, "缺少必填参数：" + ex.getParameterName());
    }

    /**
     * 参数类型不匹配，例如把 "abc" 传给 Integer 类型的参数。
     *
     * @param ex 异常
     * @return 统一失败响应
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result<Void> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        log.warn("参数类型不匹配 | parameter={} | value={}", ex.getName(), ex.getValue());
        return Result.fail(ResultCode.PARAM_ERROR,
                "参数 " + ex.getName() + " 类型不正确：" + ex.getValue());
    }

    /**
     * 请求体无法解析（JSON 格式错误、字段类型不符等）。
     *
     * @param ex 异常
     * @return 统一失败响应
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> handleMessageNotReadable(HttpMessageNotReadableException ex) {
        log.warn("请求体解析失败 | message={}", ex.getMessage());
        return Result.fail(ResultCode.PARAM_ERROR, "请求体格式错误，无法解析");
    }

    /**
     * 请求方法不支持，例如用 GET 调用 POST 接口。
     *
     * @param ex 异常
     * @return 统一失败响应
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public Result<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        log.warn("请求方法不支持 | method={} | message={}", ex.getMethod(), ex.getMessage());
        return Result.fail(ResultCode.METHOD_NOT_ALLOWED,
                "请求方法 " + ex.getMethod() + " 不被支持");
    }

    /**
     * 静态资源 / 路径不存在，用于替代默认的 404 页面。
     *
     * @param ex 异常
     * @return 统一失败响应
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public Result<Void> handleNoResourceFound(NoResourceFoundException ex) {
        log.warn("请求路径不存在 | path={}", ex.getResourcePath());
        return Result.fail(ResultCode.RESOURCE_NOT_FOUND, "请求路径不存在：" + ex.getResourcePath());
    }

    /**
     * 方法级鉴权失败（{@code @PreAuthorize} 拒绝）。
     *
     * <p><b>为什么必须单独处理</b>：{@code @PreAuthorize} 的校验发生在 Controller 方法调用时，
     * 此时请求已经进入 DispatcherServlet，抛出的 {@link AccessDeniedException} 会先被
     * {@code @RestControllerAdvice} 捕获。若不单独处理，就会落到下面的兜底分支，
     * 把"权限不足"错误地报成 10002 系统内部错误，掩盖真实原因。</p>
     *
     * <p>同时区分匿名与已登录：匿名用户应得到 20001（去登录），
     * 已登录用户才得到 20002（权限不够），避免给前端错误的引导。</p>
     *
     * @param ex 授权异常
     * @return 统一失败响应
     */
    @ExceptionHandler(AccessDeniedException.class)
    public Result<Void> handleAccessDenied(AccessDeniedException ex) {
        if (SecurityUtils.getLoginUserOrNull() == null) {
            log.warn("匿名用户访问受保护资源 | message={}", ex.getMessage());
            return Result.fail(ResultCode.UNAUTHORIZED);
        }
        log.warn("权限不足 | message={}", ex.getMessage());
        return Result.fail(ResultCode.FORBIDDEN);
    }

    /**
     * 对象存储异常。
     *
     * <p>存储故障属于基础设施问题而非用户输入问题，必须记录完整堆栈，
     * 但对外只暴露统一的友好提示，不泄漏 endpoint、bucket 等内部信息。</p>
     *
     * @param ex 存储异常
     * @return 统一失败响应
     */
    @ExceptionHandler(StorageException.class)
    public Result<Void> handleStorageException(StorageException ex) {
        log.error("对象存储异常 | code={} | message={}", ex.getCode(), ex.getMessage(), ex);
        return Result.fail(ex.getCode(), ResultCode.STORAGE_ERROR.getMessage());
    }

    /**
     * 缓存 / 会话存储（Redis）不可用。
     *
     * <p>阶段8 起会话与缓存依赖 Redis。这类故障必须与"用户操作错误"明确区分：
     * 若落到兜底分支，用户会收到 10002（系统内部错误）而无从判断"是我的问题还是会话服务的问题"。
     * 单独处理并给出 10007，让前端能提示"会话服务暂不可用，请稍后重试"。</p>
     *
     * @param ex Redis 连接异常
     * @return 统一失败响应
     */
    @ExceptionHandler(RedisConnectionFailureException.class)
    public Result<Void> handleRedisUnavailable(RedisConnectionFailureException ex) {
        log.error("会话/缓存存储不可用 | message={}", ex.getMessage(), ex);
        return Result.fail(ResultCode.CACHE_UNAVAILABLE);
    }

    /**
     * 数据库访问异常。
     *
     * <p>单独处理的实际收益是<b>日志可辨识</b>：`DataAccessException` 的具体子类名
     * （如 `DeadlockLoserDataAccessException`、`DuplicateKeyException`）会直接打在日志里，
     * 排查"偶发失败"时不必再到堆栈里翻根因。
     * 这类问题一律按系统异常记 error + 堆栈，对外仍是统一的 10002。</p>
     *
     * @param ex 数据访问异常
     * @return 统一失败响应
     */
    @ExceptionHandler(DataAccessException.class)
    public Result<Void> handleDataAccessException(DataAccessException ex) {
        log.error("数据库访问异常 | type={} | message={}", ex.getClass().getSimpleName(), ex.getMessage(), ex);
        return Result.fail(ResultCode.SYSTEM_ERROR);
    }

    /**
     * 兜底异常：未预期的运行时异常，打印完整堆栈便于排查。
     *
     * @param ex 异常
     * @return 统一失败响应
     */
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.OK)
    public Result<Void> handleException(Exception ex) {
        log.error("系统异常 | type={} | message={}", ex.getClass().getName(), ex.getMessage(), ex);
        return Result.fail(ResultCode.SYSTEM_ERROR);
    }
}
