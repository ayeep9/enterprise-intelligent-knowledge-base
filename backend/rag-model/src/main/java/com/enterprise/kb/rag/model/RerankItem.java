package com.enterprise.kb.rag.model;

/**
 * 【P4-08】重排结果条目。
 *
 * <p>{@code index} 是<b>入参 passages 的下标</b>，不是重排后的名次。调用方按分数排序后
 * 仍要靠它找回原始分片——很多重排接口只回 `{index, score}`，如果只回分数就没法把分数写回分片。</p>
 *
 * @param index 原始下标
 * @param score 模型分（越大越相关）
 * @author 企业智能知识库项目组
 */
public record RerankItem(int index, double score) {
}
