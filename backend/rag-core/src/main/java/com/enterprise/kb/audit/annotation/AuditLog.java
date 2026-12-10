package com.enterprise.kb.audit.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【P2-14 / P2-15】操作审计埋点注解。
 *
 * <p>可标注在 <b>Controller 类</b>（该类全部接口生效）或<b>具体方法</b>（方法级优先）。
 * 由 {@code OperationAuditAspect} 统一拦截并异步落库，<b>不侵入任何业务 Service 主流程</b>。</p>
 *
 * <p><b>P2-15 补齐说明</b>：为覆盖"知识库/文档等常规读写接口"，注解新增类级支持，
 * 且 {@link #action()} 允许留空——留空时由切面按"HTTP 方法 + 方法名"自动派生
 * （如 {@code POST_CREATE} / {@code PUT_UPDATE}），避免为每个接口手写操作类型。</p>
 *
 * <p><b>快照语义（如实说明）</b>：{@code beforeSnapshot} 为执行前对象关键字段（按 {@link #snapshotType()}）
 * 与入参摘要；{@code afterSnapshot} 为方法返回值摘要（通用切面不回查对象最终状态）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Documented
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface AuditLog {

    /** 模块名称（KB / DOCUMENT / DEAD_LETTER / RECYCLE / TASK） */
    String module();

    /**
     * 操作类型；留空表示由切面自动派生为 {@code HTTP方法_方法名大写}。
     *
     * @return 操作类型，或空串表示自动派生
     */
    String action() default "";

    /**
     * 执行前快照的对象类型：{@code KB} / {@code DOCUMENT} / {@code NONE}。
     *
     * @return 快照类型
     */
    String snapshotType() default "NONE";

    /**
     * 业务对象ID取自第几个方法参数（从 0 开始）；{@code -1} 表示不取。
     *
     * @return 参数下标
     */
    int targetIdIndex() default 0;

    /** 业务对象名称（可选，静态文本） */
    String targetName() default "";

    /**
     * 【P2-17】是否采集快照（执行前的对象关键字段快照 + 执行后的返回值快照）。
     *
     * <p>默认 {@code true}，与 P2-14/P2-15 的行为完全一致。置为 {@code false} 时，
     * 该接口只记录"操作事实"——模块、操作类型、业务对象ID、操作人/IP/UA、耗时、入参摘要、
     * 执行结果与错误信息，<b>不采集前后快照</b>。</p>
     *
     * <p><b>什么时候需要关掉</b>：明细数据本身就是敏感/超大的接口（例如导出、批量下载）。
     * 注意，仅仅"返回流式响应"并不需要手动关快照——切面已经能自动识别
     * {@code Resource} / 流式 / 二进制返回类型并跳过快照，避免读取响应体
     * （见 {@code OperationAuditAspect}）；本开关用于"业务上根本不该留快照"的场景。</p>
     *
     * @return true 表示采集快照（默认）
     */
    boolean snapshot() default true;
}
