package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-12】失败案例标签字典项 VO（{@code GET /api/rag/failure-case/label/list} 的返回元素）。
 *
 * <p>前端用它在标签多选框与标签列上做"编码 → 中文"的映射，
 * 因此<b>字典必须由后端下发</b>：标签规则只改后端时，前端不需要跟着改常量。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagCaseLabelVO {

    /** 标签编码（筛选参数与导出文件里使用的字面量，如 {@code no_chunk_retrieved}） */
    private String code;

    /** 中文短名（如 {@code 无召回}） */
    private String label;

    /** 规则说明（前端悬浮提示） */
    private String description;

    /**
     * 是否由反馈派生（{@code true}=筛选时走反馈表，而非 {@code extra_json}）。
     *
     * <p>只有 {@code user_dislike} 为 {@code true}；前端据此提示"该标签随反馈变化、不落库"。</p>
     */
    private Boolean derived;
}
