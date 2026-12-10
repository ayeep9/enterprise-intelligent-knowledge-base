package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-15】检索历史导出/管理端查询入参。
 *
 * <p><b>为什么单独一套入参而不是复用 P3-08 的 {@code RagQueryHistoryQuery}</b>：
 * P3-08 那套是"我的历史"语义（{@code allUsers} 是一个越权开关，管理员特殊处理）；
 * 本接口是<b>管理端导出</b>语义，筛选维度更多（多知识库、点赞/点踩、慢查询、指定用户），
 * 硬塞进老 DTO 会让两个接口的参数含义互相污染。</p>
 *
 * <p><b>校验口径</b>：与 P3-08 一致——DTO 只做绑定，规则全部在
 * {@code RagQueryExportService} 内显式校验并统一返回 10001（避免 {@code @ModelAttribute}
 * 绑定失败抛 {@code BindException} 漏成系统错误码）。</p>
 *
 * <p><b>慢查询筛选</b>：{@code slowOnly=true} 时按 P3-14 的慢查询阈值派生判定，
 * 即 {@code elapsed_ms > 生效阈值}，不落库、不改表结构；阈值支持单库覆盖
 * （Redis {@code kb:rag:slow:cfg:{kbId}}），仅在只筛选单个知识库时生效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagQueryExportQuery {

    /** 创建时间起（含），格式 {@code yyyy-MM-dd HH:mm:ss}；为空按默认窗口（见 Service） */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime startTime;

    /** 创建时间止（含），格式 {@code yyyy-MM-dd HH:mm:ss}；为空取当前时间 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime endTime;

    /** 知识库ID多选（任一命中；为空表示不限） */
    private List<Long> kbIds;

    /** 反馈类型筛选：{@code like} / {@code dislike}；为空表示不限（含无反馈） */
    private String feedbackType;

    /** 是否只看慢查询（{@code true} 时追加 elapsed_ms &gt; 阈值） */
    private Boolean slowOnly;

    /** 指定用户ID（仅管理员生效；非管理员传了也会被强制改为本人） */
    private Long userId;

    /** 页码（从 1 开始） */
    private Long current = 1L;

    /** 每页条数（1~100） */
    private Long size = 10L;
}
