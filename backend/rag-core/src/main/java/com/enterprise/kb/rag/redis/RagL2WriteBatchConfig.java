package com.enterprise.kb.rag.redis;

import java.util.List;

/**
 * 【P3-28】L2 缓存写批量的不可变配置快照。
 *
 * <p>运行期只读该快照，刷新失败时整体替换为上一版，不做字段级合并，避免「一半新一半旧」。</p>
 *
 * @param enable               总开关
 * @param batchMaxSize         单批上限
 * @param batchFlushThresholdMs 提前刷出时长（毫秒）
 * @param flushOnRequestEnd    请求结束是否刷出
 * @param loadedAt             加载时间戳（毫秒）
 * @author 企业智能知识库项目组
 */
public record RagL2WriteBatchConfig(boolean enable,
                                    int batchMaxSize,
                                    long batchFlushThresholdMs,
                                    boolean flushOnRequestEnd,
                                    long loadedAt) {

    /**
     * 归一化构造：把越界值收敛到安全区间，保证快照自身始终可用。
     */
    public RagL2WriteBatchConfig {
        if (batchMaxSize < 1) {
            batchMaxSize = RagL2WriteBatchProperties.DEFAULT_BATCH_MAX_SIZE;
        }
        batchMaxSize = Math.min(batchMaxSize, RagL2WriteBatchProperties.MAX_BATCH_MAX_SIZE);
        if (batchFlushThresholdMs < 0L) {
            batchFlushThresholdMs = RagL2WriteBatchProperties.DEFAULT_BATCH_FLUSH_THRESHOLD_MS;
        }
        batchFlushThresholdMs = Math.min(batchFlushThresholdMs,
                RagL2WriteBatchProperties.MAX_BATCH_FLUSH_THRESHOLD_MS);
        if (loadedAt <= 0L) {
            loadedAt = System.currentTimeMillis();
        }
    }

    /**
     * 默认快照（关闭态）。
     *
     * @return 默认配置
     */
    public static RagL2WriteBatchConfig defaults() {
        return new RagL2WriteBatchConfig(
                RagL2WriteBatchProperties.DEFAULT_ENABLE,
                RagL2WriteBatchProperties.DEFAULT_BATCH_MAX_SIZE,
                RagL2WriteBatchProperties.DEFAULT_BATCH_FLUSH_THRESHOLD_MS,
                RagL2WriteBatchProperties.DEFAULT_FLUSH_ON_REQUEST_END,
                System.currentTimeMillis());
    }

    /**
     * 从配置绑定对象生成快照。
     *
     * @param properties 配置对象
     * @return 快照
     */
    public static RagL2WriteBatchConfig from(RagL2WriteBatchProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagL2WriteBatchConfig(
                properties.enabled(),
                properties.safeBatchMaxSize(),
                properties.safeBatchFlushThresholdMs(),
                properties.isFlushOnRequestEnd(),
                System.currentTimeMillis());
    }

    /**
     * 声明式摘要（日志/端点用）。
     *
     * @return 摘要串
     */
    public String summary() {
        return "[enable=" + enable
                + ", batchMaxSize=" + batchMaxSize
                + ", batchFlushThresholdMs=" + batchFlushThresholdMs
                + ", flushOnRequestEnd=" + flushOnRequestEnd + "]";
    }

    /**
     * 字段名清单（端点/测试用）。
     *
     * @return 字段名列表
     */
    public static List<String> fieldNames() {
        return List.of("enable", "batchMaxSize", "batchFlushThresholdMs", "flushOnRequestEnd");
    }
}
