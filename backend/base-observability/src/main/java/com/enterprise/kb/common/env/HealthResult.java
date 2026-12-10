package com.enterprise.kb.common.env;

import com.enterprise.kb.common.error.ErrorCode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【E-06】单个组件的预检结果。
 *
 * <p>预检与业务健康检查（{@code /actuator/health}）是两件事：预检发生在 Bean 初始化<b>之前</b>，
 * 决定"进程该不该继续启动"，所以它必须是一个不依赖任何 Spring Bean 的纯数据对象；
 * 这里的 {@code errorCode} 直接复用 E-01 的码，失败时抛出的异常也用它，保证
 * 日志 / 指标 / 异常三处口径一致。</p>
 *
 * @param component 组件名（nacos / mysql / redis / milvus / minio）
 * @param up        是否可用
 * @param costMs    本次探测耗时（毫秒）
 * @param message   结果描述（成功为简讯，失败为根因摘要，禁止包含密码）
 * @param errorCode 失败时的统一错误码，成功为 {@link ErrorCode#SUCCESS}
 * @author 企业智能知识库项目组
 */
public record HealthResult(String component, boolean up, long costMs, String message, ErrorCode errorCode) {

    /**
     * 构造一个"可用"结果。
     *
     * @param component 组件名
     * @param costMs    耗时
     * @param message   描述
     * @return 结果
     */
    public static HealthResult up(String component, long costMs, String message) {
        return new HealthResult(component, true, costMs, message == null ? "ok" : message, ErrorCode.SUCCESS);
    }

    /**
     * 构造一个"不可用"结果。
     *
     * @param component 组件名
     * @param costMs    耗时
     * @param message   失败原因摘要
     * @param errorCode 统一错误码
     * @return 结果
     */
    public static HealthResult down(String component, long costMs, String message, ErrorCode errorCode) {
        return new HealthResult(component, false, costMs, message == null ? "unavailable" : message,
                errorCode == null ? ErrorCode.DEPENDENCY_UNAVAILABLE : errorCode);
    }

    /**
     * 供日志与运维接口使用的视图。
     *
     * @return 有序 Map
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("component", component);
        view.put("up", up);
        view.put("costMs", costMs);
        view.put("message", message);
        view.put("code", errorCode == null ? ErrorCode.SUCCESS.code() : errorCode.code());
        return view;
    }

    /**
     * 单行日志文本，便于 grep 与大盘解析。
     *
     * @return 形如 {@code mysql=UP(12ms)}
     */
    public String shortText() {
        return component + "=" + (up ? "UP" : "DOWN") + "(" + costMs + "ms)";
    }
}
