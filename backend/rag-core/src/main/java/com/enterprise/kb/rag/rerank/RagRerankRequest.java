package com.enterprise.kb.rag.rerank;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

/**
 * 【P3-03】Rerank 请求体（兼容通用 {@code POST /rerank} 协议）。
 *
 * <p>与主流服务（BGE / Jina / 百炼兼容模式）保持一致：
 * {@code {model, query, documents, top_n}}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagRerankRequest {

    /** 模型名称 */
    private String model;

    /** 用户查询 */
    private String query;

    /** 候选文档文本 */
    private List<String> documents;

    /** 期望返回条数 */
    private Integer topN;
}
