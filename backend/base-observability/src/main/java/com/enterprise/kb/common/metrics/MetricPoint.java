package com.enterprise.kb.common.metrics;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【E-11】方法级埋点注解。
 *
 * <p>标在 Controller / Service 的公开方法上，由 {@link MetricPointAspect} 自动记录：</p>
 * <ul>
 *     <li>调用次数（{@code <name>.calls_total}）；</li>
 *     <li>耗时（{@code <name>_duration_seconds}，仅 {@link MetricType#TIMER}）；</li>
 *     <li>结果标签 {@code outcome=SUCCESS|FAILED}；</li>
 *     <li>失败时 {@code errorCode}（E-01 数字码，非业务异常记 {@code unknown}）。</li>
 * </ul>
 *
 * <p><b>标签纪律</b>：注解里的 {@code tags} 只能是"低基数静态标签"（如 {@code api=v1}）。
 * 写 {@code userId=…} 这类键会被白名单丢弃，写了动态值也会被替换成 {@code __redacted__}——
 * 指标的职责是聚合，明细属于 E-10 结构化日志。</p>
 *
 * @author 企业智能知识库项目组
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface MetricPoint {

    /**
     * 指标名基名（可省略）。省略时统一用
     * {@code app.base.method.duration_seconds} + {@code method} 标签，
     * 避免"每个方法一个指标名"把指标数量本身搞成高基数。
     *
     * @return 基名
     */
    String name() default "";

    /**
     * 埋点类型。
     *
     * @return 类型
     */
    MetricType type() default MetricType.TIMER;

    /**
     * 静态标签，格式 {@code key=value}。
     *
     * @return 标签数组
     */
    String[] tags() default {};

    /**
     * 是否在异常时记录失败计数（默认记录）。
     *
     * @return 是否记录异常
     */
    boolean recordException() default true;

    /**
     * 是否在成功时记录计数（默认记录）。
     *
     * @return 是否记录成功
     */
    boolean recordSuccess() default true;
}
