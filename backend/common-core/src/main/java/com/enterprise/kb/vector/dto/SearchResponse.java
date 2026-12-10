package com.enterprise.kb.vector.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * 向量检索响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "向量检索结果")
public class SearchResponse {

    /** 原始查询文本 */
    private final String query;

    /** 使用的 Embedding 实现标识 */
    private final String provider;

    /** 向量维度 */
    private final int dimension;

    /** 实际参与检索的知识库ID（与用户可见集合求交后的结果） */
    private final List<Long> searchedKbIds;

    /** 请求的返回条数 */
    private final int topK;

    /** 实际命中条数 */
    private final int hitCount;

    /** 检索耗时（毫秒） */
    private final long elapsedMs;

    /** 命中项 */
    private final List<SearchHit> hits;
}
