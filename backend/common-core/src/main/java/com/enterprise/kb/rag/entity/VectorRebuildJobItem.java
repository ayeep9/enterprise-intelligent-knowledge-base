package com.enterprise.kb.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 【P5-04】向量重建任务子项：一个知识库一行。
 *
 * <p>主任务（{@code kb_vector_rebuild_job}）记录整批重建的维度、触发人、总进度；
 * 子项记录"这个知识库跑了多少、成功还是失败、为什么失败"。多库场景下前者只能回答
 * "还没完成"，后者才能回答"卡在哪个库"。</p>
 *
 * <p>状态取值与主任务不完全一致：这里没有 ROLLBACK——回滚是整批集合维度的动作，
 * 不是单个库能独立决定的。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_vector_rebuild_job_item")
public class VectorRebuildJobItem {

    /** 待开始 */
    public static final String STATUS_INIT = "INIT";

    /** 进行中 */
    public static final String STATUS_RUNNING = "RUNNING";

    /** 已完成 */
    public static final String STATUS_SUCCESS = "SUCCESS";

    /** 已失败 */
    public static final String STATUS_FAILED = "FAILED";

    /** 主键（自增） */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属重建任务ID */
    private String jobId;

    /** 知识库ID */
    private Long kbId;

    /** 知识库名称（快照） */
    private String kbName;

    /** 状态 */
    private String status;

    /** 该库切片总数 */
    private Integer chunkTotal;

    /** 该库已完成向量化切片数 */
    private Integer chunkFinished;

    /**
     * 【P5-05】该库已被人工重触发的次数（默认 0）。
     *
     * <p>存量子项没有这一列值，MySQL 的 {@code DEFAULT 0} 会让历史数据自动读成 0——
     * 即"老任务还能正常重试 3 次"，符合兼容预期。</p>
     */
    private Integer retryTimes;

    /** 失败原因 */
    private String errorMsg;

    /** 计时起点（重触发时重置） */
    private LocalDateTime createTime;

    /** 结束时间 */
    private LocalDateTime finishTime;

    /**
     * 是否已结束（成功或失败）。
     *
     * @return 已结束返回 true
     */
    public boolean finished() {
        return STATUS_SUCCESS.equals(status) || STATUS_FAILED.equals(status);
    }
}
