package com.enterprise.kb.rag.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-15】导出提交入参（与查询入参同筛选维度，但不带分页——导出是全量区间）。
 *
 * <p>单独建类的原因：导出接口必须按 {@code POST} 提交（筛选维度多、可重复提交），
 * 且<b>不应该</b>让调用方误以为可以传 {@code current/size} 来"导出第几页"——
 * 导出永远是"筛选结果 + 单次上限"的语义。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagQueryExportSubmitRequest {

    /** 创建时间起（含）；为空按默认窗口 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime startTime;

    /** 创建时间止（含）；为空取当前时间 */
    @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime endTime;

    /** 知识库ID多选（任一命中；为空表示不限） */
    private List<Long> kbIds;

    /** 反馈类型筛选：{@code like} / {@code dislike}；为空表示不限 */
    private String feedbackType;

    /** 是否只导出慢查询 */
    private Boolean slowOnly;

    /** 指定用户ID（仅管理员生效） */
    private Long userId;
}
