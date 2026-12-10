package com.enterprise.kb.rag.rewrite;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 【P3-04】改写响应体（容错解析多种形态）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class RagRewriteResponse {

    /** 形态一：{@code {"queries":[...]}} */
    private List<String> queries;

    /** 形态二：{@code {"rewritten_queries":[...]}} */
    @JsonProperty("rewritten_queries")
    private List<String> rewrittenQueries;

    /** 形态三：OpenAI 兼容 */
    private List<Choice> choices;

    /** 形态四：包装层 {@code {"output":{"queries":[...]}}} */
    private Output output;

    /**
     * 取有效查询列表（按形态依次尝试）。
     *
     * @return 查询列表（可能为空）
     */
    public List<String> effectiveQueries() {
        if (queries != null && !queries.isEmpty()) {
            return queries;
        }
        if (rewrittenQueries != null && !rewrittenQueries.isEmpty()) {
            return rewrittenQueries;
        }
        if (output != null && output.getQueries() != null && !output.getQueries().isEmpty()) {
            return output.getQueries();
        }
        if (choices != null && !choices.isEmpty() && choices.get(0).getMessage() != null) {
            String content = choices.get(0).getMessage().getContent();
            if (content != null && !content.isBlank()) {
                return parseContent(content);
            }
        }
        return List.of();
    }

    /**
     * 解析模型返回的文本内容（兼容 JSON 数组与按行分隔）。
     *
     * @param content 文本
     * @return 查询列表
     */
    private List<String> parseContent(String content) {
        String text = content.trim();
        if (text.startsWith("[")) {
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper()
                        .readValue(text, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
                        });
            } catch (Exception ignored) {
                // 落到按行解析
            }
        }
        return java.util.Arrays.stream(text.split("\r?\n"))
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .toList();
    }

    /**
     * OpenAI 兼容的单条 choice。
     *
     * @author 企业智能知识库项目组
     */
    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Choice {

        /** 消息体 */
        private Message message;
    }

    /**
     * 消息体。
     *
     * @author 企业智能知识库项目组
     */
    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Message {

        /** 文本内容 */
        private String content;
    }

    /**
     * 网关包装层。
     *
     * @author 企业智能知识库项目组
     */
    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Output {

        /** 查询列表 */
        private List<String> queries;
    }
}
