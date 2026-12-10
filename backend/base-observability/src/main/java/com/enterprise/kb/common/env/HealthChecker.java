package com.enterprise.kb.common.env;

/**
 * 【E-06】环境健康检查 SPI。
 *
 * <p>每个中间件一个实现，只回答两个问题：<b>你是不是强依赖</b>、<b>你现在能不能连通</b>。
 * 实现必须满足三条约束：</p>
 * <ol>
 *     <li><b>不抛异常</b>：任何失败都收敛成 {@link HealthResult#down}，由上层决定是终止启动还是跳过；</li>
 *     <li><b>不依赖 Spring Bean</b>：预检发生在 {@code ApplicationPreparedEvent}，此时业务 Bean 尚未创建，
 *         实现只能靠构造参数里的地址/账号与 JDK 客户端；</li>
 *     <li><b>只做连通性探测</b>：不建表、不写 key、不传数据、不做业务校验。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
public interface HealthChecker {

    /**
     * 组件名（与配置键、指标 tag 保持一致）。
     *
     * @return 组件名
     */
    String component();

    /**
     * 是否强依赖。
     *
     * @return true 表示失败即终止启动
     */
    boolean strong();

    /**
     * 执行一次探测（内部含重试与超时包装）。
     *
     * @param timeoutMs 单次尝试的连接超时（毫秒）
     * @return 探测结果，永不为 null
     */
    HealthResult check(int timeoutMs);
}
