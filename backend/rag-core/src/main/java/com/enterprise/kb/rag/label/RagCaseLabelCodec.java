package com.enterprise.kb.rag.label;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【P3-12】标签的 JSON 编解码器：{@code extra_json} 列里标签的<b>唯一</b>读写口径。
 *
 * <p>落库结构固定为：</p>
 *
 * <pre>{@code
 * {"case_labels":["no_chunk_retrieved","query_too_long"]}
 * }</pre>
 *
 * <p><b>为什么单独抽一个编解码器而不是散在服务里</b>：写入方（{@code RagQueryHistoryService}）
 * 与读取方（{@code RagFailureCaseService}）必须用同一个键名与同一个容错口径；
 * 一旦两边各自拼字符串，键名/数组包裹方式稍有偏差就会变成"写得进、查不出"的静默错。</p>
 *
 * <p><b>容错原则（读取侧）</b>：extra_json 是"扩展字段"，历史数据里可能存在
 * {@code NULL}、非法 JSON、{@code case_labels} 为标量/null、含未知编码等各种情况。
 * 读取一律降级为"能认出几个算几个"，<b>绝不因为标签字段异常而让整条案例查不出来</b>。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public final class RagCaseLabelCodec {

    /** extra_json 里标签数组的键名（与库内 SQL {@code $.case_labels} 路径一致，不可随意改动） */
    public static final String EXTRA_KEY_CASE_LABELS = "case_labels";

    private static final TypeReference<List<String>> CODE_LIST = new TypeReference<>() {
    };

    private RagCaseLabelCodec() {
        // 工具类，禁止实例化
    }

    /**
     * 序列化标签为 {@code extra_json} 字符串。
     *
     * @param objectMapper 项目统一 ObjectMapper
     * @param labels       标签（可空）
     * @return JSON 字符串；无标签返回 {@code null}（落库即 NULL，存量行口径一致）
     * @throws Exception 序列化失败（由调用方降级处理）
     */
    public static String toJson(ObjectMapper objectMapper, List<RagCaseLabel> labels) throws Exception {
        if (labels == null || labels.isEmpty()) {
            return null;
        }
        Map<String, Object> extra = new LinkedHashMap<>(2);
        extra.put(EXTRA_KEY_CASE_LABELS, labels.stream().map(RagCaseLabel::getCode).toList());
        return objectMapper.writeValueAsString(extra);
    }

    /**
     * 从 {@code extra_json} 解析标签（容错：任何异常/非法结构都返回空列表）。
     *
     * <p>未知编码会被 {@link RagCaseLabel#fromCodes} 跳过，因此"标签字典缩编"不会影响历史数据可读性。</p>
     *
     * @param objectMapper 项目统一 ObjectMapper
     * @param extraJson    extra_json 原文（可空）
     * @return 已识别的标签（可能为空，绝不为 {@code null}）
     */
    public static List<RagCaseLabel> parse(ObjectMapper objectMapper, String extraJson) {
        if (extraJson == null || extraJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(extraJson);
            if (node == null || !node.isObject()) {
                return List.of();
            }
            JsonNode labelsNode = node.get(EXTRA_KEY_CASE_LABELS);
            if (labelsNode == null || !labelsNode.isArray() || labelsNode.isEmpty()) {
                return List.of();
            }
            List<String> codes = objectMapper.convertValue(labelsNode, CODE_LIST);
            return RagCaseLabel.fromCodes(codes);
        } catch (Exception ex) {
            // 扩展字段脏数据不应影响案例查询：降级为"无标签"
            log.debug("【P3-12】extra_json 标签解析失败（按无标签处理） | 原因={}", ex.getMessage());
            return List.of();
        }
    }
}
