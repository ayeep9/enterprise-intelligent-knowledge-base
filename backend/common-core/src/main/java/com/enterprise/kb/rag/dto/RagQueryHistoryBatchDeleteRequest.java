package com.enterprise.kb.rag.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 【P3-08】检索历史批量删除入参。
 *
 * <p>请求体走 {@code @Valid}（{@code @RequestBody}），校验失败由全局异常处理器统一返回 10001。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class RagQueryHistoryBatchDeleteRequest {

    /** 待删除的记录ID列表（单次上限 100，避免超长 IN 列表拖垮数据库） */
    @NotEmpty(message = "请选择要删除的检索历史")
    @Size(max = 100, message = "单次最多删除 100 条检索历史")
    private List<@NotNull(message = "记录ID不能为空")
            @Positive(message = "记录ID必须为正整数") Long> ids;
}
