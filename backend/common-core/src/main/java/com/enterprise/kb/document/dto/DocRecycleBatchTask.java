package com.enterprise.kb.document.dto;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 【P2-13】文档回收站批量任务（Redis 持久化 + 进度查询响应）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class DocRecycleBatchTask {

    /** 批量恢复 */
    public static final String TYPE_RESTORE = "RESTORE";

    /** 批量永久物理删除 */
    public static final String TYPE_REMOVE = "REMOVE";

    /** 运行中 */
    public static final String STATUS_RUNNING = "RUNNING";

    /** 已完成（含部分失败） */
    public static final String STATUS_COMPLETED = "COMPLETED";

    /** 任务ID（UUID） */
    private String taskId;

    /**
     * 【P2-26】对应的异步任务中心任务ID（{@code kb_async_task.task_id}）。
     *
     * <p>本 DTO 的任务快照仍存 Redis（保留 7 天），异步任务中心的记录是持久化版本；
     * 两者通过该字段关联，便于从回收站批量任务跳到"异步任务管理"查看详情或取消。</p>
     */
    private String asyncTaskId;

    /** 任务类型 */
    private String type;

    /** 任务状态 */
    private String status;

    /** 提交条数（去重后） */
    private int total;

    /** 已处理条数 */
    private int processed;

    /** 成功条数 */
    private int success;

    /** 失败条数 */
    private int failed;

    /** 跳过条数（未删除、已恢复、记录不存在、知识库已删除等） */
    private int skipped;

    /** 逐条明细 */
    private List<DocRecycleItemResult> results = new ArrayList<>();

    /** 结果说明 */
    private String message;

    /** 开始时间 */
    private LocalDateTime startTime;

    /** 结束时间 */
    private LocalDateTime endTime;

    /**
     * 单条执行结果。
     */
    @Getter
    @Setter
    public static class DocRecycleItemResult {

        /** 文档ID */
        private Long docId;

        /** 所属知识库ID */
        private Long kbId;

        /** 文档名称 */
        private String fileName;

        /** 是否实际执行（false=幂等跳过/被规则拦截） */
        private boolean executed;

        /** 是否成功 */
        private boolean success;

        /** 说明 */
        private String message;

        /**
         * 构造结果。
         *
         * @param docId    文档ID
         * @param kbId     知识库ID
         * @param fileName 文件名
         * @param executed 是否执行
         * @param success  是否成功
         * @param message  说明
         */
        public DocRecycleItemResult(Long docId, Long kbId, String fileName,
                                    boolean executed, boolean success, String message) {
            this.docId = docId;
            this.kbId = kbId;
            this.fileName = fileName;
            this.executed = executed;
            this.success = success;
            this.message = message;
        }

        /** Jackson 反序列化需要 */
        public DocRecycleItemResult() {
        }
    }
}
