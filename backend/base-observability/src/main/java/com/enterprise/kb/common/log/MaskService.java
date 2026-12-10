package com.enterprise.kb.common.log;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 【E-10】日志脱敏服务。
 *
 * <p><b>只作用于日志</b>：入参 Map / Bean 会被复制成新结构再脱敏，原始对象不被修改；
 * 数据库、缓存、接口响应里的数据<b>不会</b>因此脱敏（这是刻意的职责边界）。</p>
 *
 * <p><b>fail-open</b>：任何异常都降级为"不脱敏原样返回"，绝不因为脱敏失败而丢日志。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaskService {

    /** 日志标签 */
    public static final String LOG_TAG = "【E-10 STRUCT-LOG】";

    /** 脱敏占位符 */
    public static final String MASK = "***";

    /**
     * 【E-11】脱敏命中计数指标基名（规约后为 {@code app.base.log.mask.hit_total}）。
     *
     * <p>标签只有 {@code field}（字段名，基数为配置/代码里的字段集合，可控）。</p>
     */
    public static final String METRIC_MASK_HIT = "app.base.log.mask.hit";

    /**
     * 敏感字段名关键字：命中即<b>整值</b>遮罩。
     *
     * <p>正则规则只能处理"值里带 {@code password=} 前缀"的形态；真实 Bean 的
     * {@code password} 字段值往往就是裸口令，因此需要按字段名兜底。</p>
     */
    private static final List<String> SENSITIVE_FIELD_HINTS = List.of(
            "password", "passwd", "pwd", "secret", "token", "credential", "apikey", "api_key",
            "authorization", "privatekey", "private_key");

    private final StructLogProperties properties;

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /**
     * 脱敏开关是否生效。
     *
     * @return 生效返回 true
     */
    public boolean active() {
        return properties != null && properties.isMaskingOn();
    }

    /**
     * 单值脱敏（按字段名匹配规则）。
     *
     * @param field 字段名，可为 null（表示只套用与字段名无关的规则）
     * @param value 原始值
     * @return 脱敏后的值；未启用时原样返回
     */
    public String maskValue(String field, String value) {
        if (value == null || value.isEmpty() || !active()) {
            return value;
        }
        if (properties.whitelisted(field)) {
            return value;
        }
        if (isSensitiveField(field)) {
            recordHit(field);
            return MASK;
        }
        String masked = value;
        try {
            for (MaskRule rule : properties.effectiveRules()) {
                if (!rule.appliesTo(field)) {
                    continue;
                }
                Pattern pattern = rule.compiled().orElse(null);
                if (pattern == null) {
                    continue;
                }
                String replacement = rule.getReplacement() == null ? MASK : rule.getReplacement();
                try {
                    masked = pattern.matcher(masked).replaceAll(replacement);
                } catch (RuntimeException ex) {
                    log.warn("{}脱敏替换失败，跳过该条规则 | field={} | regex={} | reason={}",
                            LOG_TAG, field, rule.getRegex(), ex.getMessage());
                }
            }
        } catch (RuntimeException ex) {
            log.warn("{}脱敏失败，降级为原值输出 | field={} | reason={}", LOG_TAG, field, ex.getMessage());
            return value;
        }
        if (!masked.equals(value)) {
            recordHit(field);
        }
        return masked;
    }

    /**
     * 【E-11】记录一次脱敏命中。
     *
     * <p>指标 {@code app.base.log.mask.hit_total{field}}（承接 E-10 遗留建议）：
     * 目的是回答"哪些接口/字段在漏敏感值"，而不是统计日志条数。
     * 只在<b>值确实被改写</b>时计数，避免把"每个字段都跑过正则"当成命中。</p>
     *
     * @param field 字段名（空值收敛为 {@code unknown}，防标签值漂移）
     */
    private void recordHit(String field) {
        try {
            String tag = field == null || field.isBlank() ? "unknown" : field;
            com.enterprise.kb.common.metrics.MetricsRegistry.increment(METRIC_MASK_HIT, "field", tag);
        } catch (RuntimeException ex) {
            log.debug("{}脱敏命中指标打点失败（已忽略） | field={} | reason={}", LOG_TAG, field, ex.getMessage());
        }
    }

    /**
     * Map 脱敏（返回新 Map，不改原对象；嵌套 Map / 集合递归处理）。
     *
     * @param source 原始 Map
     * @return 脱敏后的新 Map
     */
    public Map<String, Object> maskMap(Map<String, Object> source) {
        if (source == null) {
            return new LinkedHashMap<>();
        }
        if (!active()) {
            return new LinkedHashMap<>(source);
        }
        Map<String, Object> masked = new LinkedHashMap<>(source.size());
        try {
            for (Map.Entry<String, Object> entry : source.entrySet()) {
                masked.put(entry.getKey(), maskObject(entry.getKey(), entry.getValue()));
            }
        } catch (RuntimeException ex) {
            log.warn("{}Map 脱敏失败，降级为原值输出 | reason={}", LOG_TAG, ex.getMessage());
            return new LinkedHashMap<>(source);
        }
        return masked;
    }

    /**
     * Bean 脱敏：先转 Map 再脱敏，返回 Map（便于直接放进日志）。
     *
     * @param bean 原始 Bean
     * @return 脱敏后的 Map；转换失败返回空 Map
     */
    public Map<String, Object> maskBean(Object bean) {
        if (bean == null) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> map = objectMapper.convertValue(bean,
                    objectMapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
            return maskMap(map);
        } catch (RuntimeException ex) {
            log.warn("{}Bean 脱敏失败，已跳过 | type={} | reason={}",
                    LOG_TAG, bean.getClass().getSimpleName(), ex.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /**
     * 递归脱敏任意值。
     *
     * @param field 字段名
     * @param value 值
     * @return 脱敏后的值
     */
    @SuppressWarnings("unchecked")
    public Object maskObject(String field, Object value) {
        if (value == null) {
            return null;
        }
        if (properties.whitelisted(field)) {
            return value;
        }
        if (value instanceof Map<?, ?> mapValue) {
            Map<String, Object> nested = new LinkedHashMap<>();
            mapValue.forEach((k, v) -> nested.put(String.valueOf(k), maskObject(String.valueOf(k), v)));
            return nested;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> items = new ArrayList<>(collection.size());
            for (Object item : collection) {
                items.add(maskObject(field, item));
            }
            return items;
        }
        if (value instanceof Number || value instanceof Boolean) {
            // 数字/布尔：未被规则改写时保留原类型，避免日志里 "7200" 这类无意义类型漂移
            String raw = String.valueOf(value);
            String masked = maskValue(field, raw);
            return masked.equals(raw) ? value : masked;
        }
        return maskValue(field, String.valueOf(value));
    }

    /**
     * 字段名是否属于敏感字段（整值遮罩）。
     *
     * @param field 字段名
     * @return 命中返回 true
     */
    public boolean isSensitiveField(String field) {
        if (field == null || field.isBlank()) {
            return false;
        }
        String lower = field.toLowerCase(java.util.Locale.ROOT);
        for (String hint : SENSITIVE_FIELD_HINTS) {
            if (lower.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 记录被脱敏的字段名（供 StructLog.maskFields 使用）。
     *
     * @param field 字段名
     * @return 是否需要记录
     */
    public boolean shouldRecord(String field) {
        return active() && !properties.whitelisted(field);
    }
}
