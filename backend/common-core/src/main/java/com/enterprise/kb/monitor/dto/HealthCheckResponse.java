package com.enterprise.kb.monitor.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-18】服务健康探测响应。
 *
 * <p><b>整体状态</b>：</p>
 * <ul>
 *     <li>{@code UP}：全部组件连通；</li>
 *     <li>{@code DEGRADED}：部分组件不可用（接口本身仍以 HTTP 200 + code 0 返回）；</li>
 *     <li>{@code DOWN}：全部组件不可用。</li>
 * </ul>
 *
 * <p><b>为什么降级也返回 200</b>：这是给后台看板用的"体检报告"，
 * 它本身必须永远保持可用；组件是否可用由 {@code components[].status} 表达，
 * 而不是让调用方从 HTTP 状态码里猜。</p>
 *
 * @param status     整体状态：UP / DEGRADED / DOWN
 * @param checkedAt  探测时间
 * @param elapsedMs  本次探测总耗时（并行探测，约等于最慢组件的耗时）
 * @param components 各组件探测结果（顺序固定：MYSQL、REDIS、MINIO、MILVUS）
 * @author 企业智能知识库项目组
 */
public record HealthCheckResponse(String status,
                                  LocalDateTime checkedAt,
                                  long elapsedMs,
                                  List<ComponentHealth> components) {

    /** 整体状态：全部连通 */
    public static final String STATUS_UP = "UP";

    /** 整体状态：部分不可用 */
    public static final String STATUS_DEGRADED = "DEGRADED";

    /** 整体状态：全部不可用 */
    public static final String STATUS_DOWN = "DOWN";

    /**
     * 单个组件的探测结果。
     *
     * @param name      组件名：MYSQL / REDIS / MINIO / MILVUS
     * @param status    组件状态：UP / DOWN
     * @param latencyMs 探测耗时（毫秒）
     * @param detail    成功时的补充信息（如 Redis 版本、Milvus 集合是否存在）
     * @param error     失败原因（超时/异常信息）；成功时为 null
     */
    public record ComponentHealth(String name,
                                  String status,
                                  long latencyMs,
                                  String detail,
                                  String error) {

        /** 组件状态：连通 */
        public static final String STATUS_UP = "UP";

        /** 组件状态：不可用（异常或超时） */
        public static final String STATUS_DOWN = "DOWN";

        /**
         * 构造"连通"结果。
         *
         * @param name      组件名
         * @param latencyMs 耗时
         * @param detail    补充信息
         * @return 探测结果
         */
        public static ComponentHealth up(String name, long latencyMs, String detail) {
            return new ComponentHealth(name, STATUS_UP, latencyMs, detail, null);
        }

        /**
         * 构造"不可用"结果。
         *
         * @param name      组件名
         * @param latencyMs 耗时
         * @param error     失败原因
         * @return 探测结果
         */
        public static ComponentHealth down(String name, long latencyMs, String error) {
            return new ComponentHealth(name, STATUS_DOWN, latencyMs, null, error);
        }
    }
}
