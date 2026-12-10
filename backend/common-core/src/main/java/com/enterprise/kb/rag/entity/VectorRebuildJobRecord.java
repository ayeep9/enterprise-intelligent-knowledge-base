package com.enterprise.kb.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P5-03】向量集合重建任务账本。
 *
 * <p><b>为什么需要落库</b>：P5-02 的 jobId 只存在于返回体与日志里，服务一重启就查不到；
 * 更要命的是"集合已删、切片已标记待向量化、异步任务在内存里"，重启即丢 → 向量路静默空窗。
 * 把任务参数与进度落库后，重启可以按 {@code RUNNING} 找回并续跑。</p>
 *
 * <p><b>只存元数据</b>：切片正文与向量仍在 {@code kb_chunk} / Milvus，
 * 这里只记"谁在什么时候、按什么维度、对哪些库、做到哪一步"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_vector_rebuild_job")
public class VectorRebuildJobRecord {

    /** 状态：已创建未开始 */
    public static final String STATUS_INIT = "INIT";

    /** 状态：执行中（重启恢复只认这个状态） */
    public static final String STATUS_RUNNING = "RUNNING";

    /** 状态：成功 */
    public static final String STATUS_SUCCESS = "SUCCESS";

    /** 状态：失败 */
    public static final String STATUS_FAILED = "FAILED";

    /** 状态：已按旧维度回滚 */
    public static final String STATUS_ROLLBACK = "ROLLBACK";

    /** 任务ID（rebuild-时间戳-uuid8，由调用方生成，便于日志里一眼认出） */
    @TableId(type = IdType.INPUT)
    private String jobId;

    /** 目标向量维度 */
    private Integer targetDimension;

    /** 状态 */
    private String status;

    /** 参与重建的知识库ID（JSON 数组，空数组表示当时没有任何切片） */
    private String knowledgeBaseIds;

    /** 本次需要重向量化的切片总数 */
    private Integer chunkTotal;

    /** 已完成向量化的切片数（watchdog 周期回算） */
    private Integer chunkFinished;

    /** 触发人 */
    private String triggerUser;

    /** 是否人工确认（口径记录，一律 true） */
    private Boolean confirm;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 最近进度更新时间 */
    private LocalDateTime updateTime;

    /** 结束时间 */
    private LocalDateTime finishTime;

    /** 失败原因（截断 500） */
    private String errorMsg;

    /** 终止态判断（成功/失败/回滚都不再推进）。 */
    public boolean finished() {
        return STATUS_SUCCESS.equals(status) || STATUS_FAILED.equals(status) || STATUS_ROLLBACK.equals(status);
    }
}
