package com.enterprise.kb.rag.model;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P4-08】模型健康快照。
 *
 * <p>设计要点：</p>
 * <ul>
 *     <li><b>不可变</b>：每次探测返回新实例，避免调用方拿到"正在被改"的对象；</li>
 *     <li><b>自带耗时与原因</b>：健康检查失败时最需要的信息是"慢在哪、为什么"，而不是一个布尔值；</li>
 *     <li><b>带触发时间</b>：健康端点按这个字段展示"最后一次探测"的可信度。</li>
 * </ul>
 *
 * @param provider  提供方（hashing / onnx-bge-m3 / ollama / openai）
 * @param model     模型名或模型文件名
 * @param status    状态
 * @param latencyMs 探测耗时（毫秒）
 * @param message   说明（失败原因或补充信息，不放大段堆栈）
 * @param checkedAt 探测时间
 * @author 企业智能知识库项目组
 */
public record ModelHealth(String provider,
                          String model,
                          ModelHealthStatus status,
                          long latencyMs,
                          String message,
                          Instant checkedAt) {

    /** 正常 */
    public static ModelHealth up(String provider, String model, long latencyMs) {
        return new ModelHealth(provider, model, ModelHealthStatus.UP, latencyMs, "", Instant.now());
    }

    /** 降级可用 */
    public static ModelHealth degraded(String provider, String model, long latencyMs, String message) {
        return new ModelHealth(provider, model, ModelHealthStatus.DEGRADED, latencyMs,
                message == null ? "" : message, Instant.now());
    }

    /** 不可用 */
    public static ModelHealth down(String provider, String model, long latencyMs, String message) {
        return new ModelHealth(provider, model, ModelHealthStatus.DOWN, latencyMs,
                message == null ? "" : message, Instant.now());
    }

    /** 是否完全健康 */
    public boolean healthy() {
        return status == ModelHealthStatus.UP;
    }

    /** 是否可用于推理（UP 与 DEGRADED 都算） */
    public boolean usable() {
        return status != ModelHealthStatus.DOWN;
    }

    /** 转成健康端点可序列化的结构 */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("provider", provider);
        map.put("model", model);
        map.put("status", status == null ? "UNKNOWN" : status.name());
        map.put("latencyMs", latencyMs);
        map.put("message", message);
        map.put("checkedAt", checkedAt == null ? "" : checkedAt.toString());
        return map;
    }
}
