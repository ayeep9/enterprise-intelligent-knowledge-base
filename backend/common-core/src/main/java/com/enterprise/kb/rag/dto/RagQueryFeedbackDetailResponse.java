package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 【P3-09】检索历史详情 + 本人反馈（详情弹窗与跨页面跳转共用）。
 *
 * <p>把"历史摘要"与"我的反馈"合成一次返回：前端从反馈管理页跳到检索历史详情时，
 * 只需一次请求即可同时拿到要展示的记录与已提交的反馈，避免详情弹窗出现两次网络往返
 * 与中间态闪烁。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQueryFeedbackDetailResponse {

    /** 检索历史摘要（复用 P3-08 的出参，字段口径完全一致） */
    private RagQueryHistoryResponse history;

    /** 当前用户对该检索历史的反馈；未提交过为 null */
    private RagQueryFeedbackResponse feedback;
}
