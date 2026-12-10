package com.enterprise.kb.vector.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-11】向量死信清理执行日志。
 *
 * <p>每次清理任务（定时或手动）写一条，用于回答"什么时候清了什么、清了多少、有没有被上限截断、是否异常"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_vector_dl_clean_log")
public class VectorDlCleanLog {

    /** 主键 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 触发方式：SCHEDULED / MANUAL */
    private String triggerType;

    /** 执行状态：COMPLETED / FAILED */
    private String status;

    /** 清理的成功死信条数（status=1 到期） */
    private Integer deletedSuccess;

    /** 清理的归档死信条数（status=2 到期） */
    private Integer deletedArchived;

    /** 保留的失败/归档死信条数（最近 N 条） */
    private Integer keptFailed;

    /** 本轮识别出的可清理候选总数 */
    private Integer candidateTotal;

    /** 是否因单次上限被截断 */
    private Boolean truncated;

    /** 开始时间 */
    private LocalDateTime startedAt;

    /** 结束时间 */
    private LocalDateTime finishedAt;

    /** 耗时（毫秒） */
    private Long durationMs;

    /** 异常信息 */
    private String errorMsg;
}
