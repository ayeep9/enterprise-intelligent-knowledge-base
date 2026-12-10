package com.enterprise.kb.common.baserate;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【E-09】接口级限流覆写注解。优先级高于全局分组规则。
 *
 * <p><b>为什么需要它</b>：分组规则是"按流量性质给一个档位"，但总有个别接口需要单独对待——
 * 例如 RAG 检索接口重排一次要几百毫秒，按 {@code BUSINESS} 的 20/秒放行会把线程池打满；
 * 又例如导出接口本来就该慢。注解让"给某个方法单独定阈值"不需要在配置里维护路径清单。</p>
 *
 * <p><b>覆盖规则</b>（逐字段，未指定的字段沿用所属分组配置）：</p>
 * <ul>
 *     <li>{@link #group()}：把该接口强制归入指定分组（默认沿用按路径自动判定的分组）；</li>
 *     <li>{@link #permitsPerSecond()} / {@link #burstCapacity()}：{@code <= 0} 表示沿用分组配置；</li>
 *     <li>{@link #dimension()}：{@link RateLimitDimension#UNSPECIFIED} 表示沿用分组配置。</li>
 * </ul>
 *
 * <p><b>注意</b>：注解只改变"用哪套阈值"，<b>不改变总开关</b>——总开关或所属分组开关关闭时，
 * 注解照样不生效（开关优先级最高，便于一键止血）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RateLimit {

    /** 强制归属的分组；默认沿用按路径自动判定的分组 */
    RateLimitGroup group() default RateLimitGroup.BUSINESS;

    /** 每秒许可数；{@code <= 0} 表示沿用分组配置 */
    int permitsPerSecond() default -1;

    /** 突发容量；{@code <= 0} 表示沿用分组配置 */
    int burstCapacity() default -1;

    /** 限流维度；{@link RateLimitDimension#UNSPECIFIED} 表示沿用分组配置 */
    RateLimitDimension dimension() default RateLimitDimension.UNSPECIFIED;

    /** 是否使用 {@link #group()} 强制覆盖路径判定的分组（{@code false} 时 {@code group()} 不生效） */
    boolean overrideGroup() default false;
}
