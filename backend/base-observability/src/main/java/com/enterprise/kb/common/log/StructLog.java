package com.enterprise.kb.common.log;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-10】结构化日志扁平模型。
 *
 * <p>字段顺序即输出顺序，与 E-02（MDC traceId）、E-01（统一错误码）、
 * E-09（限流日志字段 group/dimension/key）保持一致，不做别名——字段名一旦定下就是日志契约，
 * 采集端（ELK / Loki）按名索引。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class StructLog {

    private String traceId;
    private String spanId;
    private String timestamp;
    private String level;
    private String logger;
    private String message;
    private Integer errorCode;
    private String exception;
    private String path;
    private String ip;
    private String userId;
    private String group;
    private String dimension;
    private String key;
    private List<String> maskFields = new ArrayList<>();
    private Map<String, Object> extra = new LinkedHashMap<>();

    /**
     * 转成保序 Map，供 Jackson 直接序列化。
     *
     * @return 保序 Map（固定字段顺序）
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("traceId", traceId);
        map.put("spanId", spanId);
        map.put("timestamp", timestamp);
        map.put("level", level);
        map.put("logger", logger);
        map.put("message", message);
        map.put("errorCode", errorCode);
        map.put("exception", exception);
        map.put("path", path);
        map.put("ip", ip);
        map.put("userId", userId);
        map.put("group", group);
        map.put("dimension", dimension);
        map.put("key", key);
        map.put("maskFields", maskFields);
        map.put("extra", extra);
        return map;
    }
}
