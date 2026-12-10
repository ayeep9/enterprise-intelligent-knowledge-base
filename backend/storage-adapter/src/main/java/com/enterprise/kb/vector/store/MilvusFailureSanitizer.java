package com.enterprise.kb.vector.store;

import java.util.Locale;

/**
 * 【P6-11 N-01】Milvus 异常对外文案脱敏器。
 *
 * <p>背景：Milvus SDK 把 Netty/gRPC 的完整异常描述塞进 {@code R.getMessage()}，
 * 之前 {@link MilvusVectorStore} 原样拼进 {@code VectorStoreException}，最终随
 * 50002 的 {@code detail} 透出 2k+ 字符的堆栈，既暴露底层通信实现，也把接口
 * 响应体撑大。对外只允许给业务化短文案，原始堆栈留在服务端日志与 span。</p>
 *
 * <p>为什么"只拦截连通性故障"：非连通性失败（参数错误、schema 不匹配等）本身
 * 就是业务排障信息，截断即可，不应统一改写成"服务不可用"。</p>
 *
 * <p>【P6-13 N-05】恢复窗口预探测失败也复用本组件：探测链路在
 * {@code MilvusClientProvider}（不同包），因此类与方法放开为 {@code public}，
 * 保证"检索、写入、删除、后台探测"出口只有一套脱敏规则。</p>
 */
public final class MilvusFailureSanitizer {

    /** 对外统一文案：不暴露 gRPC/Netty 实现细节。 */
    public static final String BUSINESS_DETAIL = "Milvus 向量服务不可用，请稍后重试";

    /** 非连通性失败的 detail 上限：保留首行可读信息，避免响应体被长栈撑爆。 */
    public static final int MAX_DETAIL = 300;

    private static final String[] CONNECTIVITY_MARKERS = {
            "deadline_exceeded", "deadline exceeded", "unavailable", "connection refused",
            "connectexception", "sockettimeout", "channel shutdown", "client is closed",
            "no route to host", "name resolution", "transport", "io exception",
            "connection reset", "connection closed"
    };

    private MilvusFailureSanitizer() {
    }

    /**
     * 判断异常描述是否属于"Milvus 服务不可达"一类（gRPC/Netty 传输层）。
     *
     * @param raw 原始异常描述，可为 null
     * @return true 表示连通性故障
     */
    public static boolean isConnectivity(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        for (String marker : CONNECTIVITY_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 【P6-13 N-05】统一脱敏入口：与检索/删除等前台链路共用同一套规则。
     *
     * <p>语义等价于 {@link #detailFor(String, String)}，单独提供 {@code sanitize}
     * 方法名是为了让"后台探测"调用点在评审时能一眼看出这里是脱敏边界。</p>
     *
     * @param action 动作名（检索/写入/删除/恢复窗口预探测…）
     * @param raw    原始异常描述
     * @return 可对外返回的短文案
     */
    public static String sanitize(String action, String raw) {
        return detailFor(action, raw);
    }

    /**
     * 生成可对外返回的 detail：连通性故障统一业务文案，其余只留首行并截断。
     *
     * @param action 动作名（检索/写入/删除…）
     * @param raw    原始异常描述
     * @return 对外 detail
     */
    public static String detailFor(String action, String raw) {
        if (isConnectivity(raw)) {
            return BUSINESS_DETAIL;
        }
        if (raw == null || raw.isBlank()) {
            return (action == null ? "Milvus 调用" : action) + "失败：未知错误";
        }
        String firstLine = raw;
        int lineBreak = raw.indexOf('\n');
        if (lineBreak > 0) {
            firstLine = raw.substring(0, lineBreak);
        }
        firstLine = firstLine.trim();
        if (firstLine.length() > MAX_DETAIL) {
            firstLine = firstLine.substring(0, MAX_DETAIL) + "...";
        }
        if (action == null || firstLine.startsWith(action)) {
            return firstLine;
        }
        return action + "失败：" + firstLine;
    }
}
