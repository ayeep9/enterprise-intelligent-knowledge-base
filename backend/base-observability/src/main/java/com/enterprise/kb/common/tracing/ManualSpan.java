package com.enterprise.kb.common.tracing;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【E-12】手动业务 Span 注解。
 *
 * <p>用于 Service 层给关键业务链路补 Span（RAG 检索、文档解析、批量向量化等），
 * 由 {@link TracingSpanAspect} 统一处理：进入创建 Span、异常打 {@code errorCode}、退出结束 Span。
 * 总开关关闭时注解完全无副作用（切面直接放行）。</p>
 *
 * <p><b>关于 tags</b>：任务书里叫 {@code tagKeys}，这里落地成 {@code key=value} 形式的静态标签，
 * 原因是 Span 标签只应承载<b>低基数、可枚举</b>的维度（如 {@code component=rag}、{@code layer=L2}）。
 * 若允许从方法入参动态取值，业务 ID / 用户 ID / 原始 IP 会直接进标签，把 Zipkin 的标签基数打爆——
 * 这正是 E-11 指标治理踩过的坑。动态明细应写结构化日志（E-10），而不是 Span 标签。
 * 仍然会经过 {@link TracingProperties#tagAllowed(String)} 白名单与敏感键脱敏。</p>
 *
 * @author 企业智能知识库项目组
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ManualSpan {

    /** Span 名称，必填，建议形如 {@code rag.retrieve} */
    String name();

    /** 静态标签，形如 {@code component=rag}；不在白名单内的键会被丢弃 */
    String[] tags() default {};

    /** Span 类型：{@code internal}（默认）/ {@code client} / {@code server} / {@code producer} / {@code consumer} */
    String kind() default "internal";
}
