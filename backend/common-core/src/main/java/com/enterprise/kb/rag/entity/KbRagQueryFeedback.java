package com.enterprise.kb.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P3-09】RAG 检索结果用户反馈（点赞/点踩）。
 *
 * <p><b>逻辑外键</b>：{@code queryHistoryId} 关联 {@code kb_rag_query_history.id}，
 * 按需求<b>不建数据库物理外键</b>，关联校验与权限校验由业务代码完成。</p>
 *
 * <p><b>唯一性</b>：{@code (user_id, query_history_id)} 上有唯一索引
 * （{@code idx_user_history}）：一条检索记录，同一用户只能有一条反馈。
 * 应用层"先查再插"在并发下会穿透，因此数据库唯一索引是最终兜底，冲突时转为更新语义。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_rag_query_feedback")
public class KbRagQueryFeedback {

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 关联检索历史ID（逻辑外键，无物理外键） */
    private Long queryHistoryId;

    /** 反馈提交人用户ID */
    private Long userId;

    /** 反馈类型：like=点赞 / dislike=点踩 */
    private String feedbackType;

    /** 文字反馈（可选，超长截断后入库） */
    private String feedbackComment;

    /** 首次提交时间 */
    private LocalDateTime createTime;

    /** 最近更新时间（切换点赞/点踩或补充评语） */
    private LocalDateTime updateTime;
}
