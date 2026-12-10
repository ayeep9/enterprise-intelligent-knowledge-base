package com.enterprise.kb.common.api;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.slf4j.MDC;

import java.io.Serializable;

/**
 * 统一响应体。
 *
 * <p>全项目所有 REST 接口统一返回该结构，前端只需一套解析逻辑：</p>
 * <pre>
 * { "code": 0, "message": "成功", "data": {...}, "traceId": "a1b2...", "timestamp": 1730000000000 }
 * </pre>
 *
 * <p>{@code code == 0} 表示业务成功；非 0 一律视为失败，前端可直接弹出 {@code message}。
 * {@code traceId} 与日志 MDC 中的 traceId 一致，便于线上问题定位。</p>
 *
 * @param <T> 业务数据类型
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@NoArgsConstructor
@Schema(name = "Result", description = "统一响应体：code=0 成功；非 0 失败，错误详情见 detail/traceId")
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Result<T> implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 业务状态码，0 表示成功，见 {@link ResultCode} */
    @Schema(description = "业务状态码，0=成功；1xxxx 通用输入、2xxxx 认证授权、3xxxx/4xxxx 业务、5xxxx 服务端依赖", example = "0")
    private int code;

    /** 提示信息，可直接展示给用户 */
    @Schema(description = "提示信息，可直接展示给用户", example = "成功")
    private String message;

    /** 业务数据，失败时为 null */
    @Schema(description = "业务数据；失败时通常为 null")
    private T data;

    /** 链路追踪 ID，用于关联服务端日志 */
    @Schema(description = "链路追踪 ID（与响应头 X-Trace-Id、服务端日志 MDC 一致）", example = "a1b2c3d4e5f6478899aabbccddeeff00")
    private String traceId;

    /** 服务端响应时间戳（毫秒） */
    @Schema(description = "服务端响应时间戳（毫秒）", example = "1730000000000")
    private long timestamp;

    /**
     * 【E-01】排障细节（可选，仅失败且业务侧允许透出时出现）。
     *
     * <p>标注 {@link JsonInclude.Include#NON_NULL} 是类级既有策略：为 null 时
     * <b>整个字段不会出现在 JSON 里</b>，因此存量成功/失败响应体逐字不变。</p>
     */
    @Schema(description = "排障细节（仅失败且允许透出时出现；成功响应不含该字段）", example = "topK 必须大于 0")
    private String detail;

    /**
     * 【E-01】请求路径（可选，仅 E-01 之后的业务异常响应携带）。
     *
     * <p>同样为 null 时不输出，保证存量响应体零变化。</p>
     */
    @Schema(description = "请求路径（仅 E-01 之后的业务异常响应携带）", example = "/api/rag/query")
    private String path;

    private Result(int code, String message, T data) {
        this.code = code;
        this.message = message;
        this.data = data;
        this.traceId = MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
        this.timestamp = System.currentTimeMillis();
    }

    /**
     * 成功响应（无数据）。
     *
     * @param <T> 数据类型
     * @return 成功的统一响应体
     */
    public static <T> Result<T> ok() {
        return new Result<>(ResultCode.SUCCESS.getCode(), ResultCode.SUCCESS.getMessage(), null);
    }

    /**
     * 成功响应（带数据）。
     *
     * @param data 业务数据
     * @param <T>  数据类型
     * @return 成功的统一响应体
     */
    public static <T> Result<T> ok(T data) {
        return new Result<>(ResultCode.SUCCESS.getCode(), ResultCode.SUCCESS.getMessage(), data);
    }

    /**
     * 成功响应（自定义提示语 + 数据）。
     *
     * @param message 提示信息
     * @param data    业务数据
     * @param <T>     数据类型
     * @return 成功的统一响应体
     */
    public static <T> Result<T> ok(String message, T data) {
        return new Result<>(ResultCode.SUCCESS.getCode(), message, data);
    }

    /**
     * 失败响应（使用预定义错误码）。
     *
     * @param resultCode 错误码枚举
     * @param <T>        数据类型
     * @return 失败的统一响应体
     */
    public static <T> Result<T> fail(ResultCode resultCode) {
        return new Result<>(resultCode.getCode(), resultCode.getMessage(), null);
    }

    /**
     * 失败响应（预定义错误码 + 覆盖提示语）。
     *
     * @param resultCode 错误码枚举
     * @param message    覆盖后的提示信息
     * @param <T>        数据类型
     * @return 失败的统一响应体
     */
    public static <T> Result<T> fail(ResultCode resultCode, String message) {
        return new Result<>(resultCode.getCode(), message, null);
    }

    /**
     * 失败响应（自定义错误码与提示语）。
     *
     * @param code    自定义业务错误码
     * @param message 提示信息
     * @param <T>     数据类型
     * @return 失败的统一响应体
     */
    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null);
    }

    /**
     * 【E-01】失败响应（统一错误码 + 可选细节 + 可选路径）。
     *
     * <p>与 {@link #fail(ResultCode, String)} 的区别：只允许 {@code detail/path} 两个
     * <b>新增可选字段</b>，不改变 code/message 语义，从而保证存量响应体兼容。</p>
     *
     * @param errorCode 统一错误码
     * @param detail    排障细节（可为 null）
     * @param path      请求路径（可为 null）
     * @param <T>       数据类型
     * @return 失败的统一响应体
     */
    public static <T> Result<T> fail(com.enterprise.kb.common.error.ErrorCode errorCode,
                                     String detail, String path) {
        com.enterprise.kb.common.error.ErrorCode code =
                errorCode == null ? com.enterprise.kb.common.error.ErrorCode.SYSTEM_ERROR : errorCode;
        Result<T> body = new Result<>(code.code(), code.message(), null);
        body.setDetail(detail);
        body.setPath(path);
        return body;
    }

    /**
     * 判断是否为业务成功响应。
     *
     * <p>注意：必须标注 {@link JsonIgnore}，否则 Jackson 会把 {@code isSuccess()} 当作
     * getter 序列化出 {@code "success"} 字段，污染对外接口契约
     * （README 约定的字段只有 code / message / data / traceId / timestamp）。
     * 该方法仅供服务端内部代码使用。</p>
     *
     * @return true 表示成功
     */
    @JsonIgnore
    public boolean isSuccess() {
        return this.code == ResultCode.SUCCESS.getCode();
    }
}
