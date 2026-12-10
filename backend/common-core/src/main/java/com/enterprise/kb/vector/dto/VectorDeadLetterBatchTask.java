package com.enterprise.kb.vector.dto;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 【P2-10】死信批量任务（Redis 持久化 + 状态查询响应）。
 *
 * <p>刻意使用"无 final 字段 + 无参构造"的简单模型：任务需要写入 Redis 并在后续请求中
 * 反序列化回来（{@link ManualRetryResult} 是不可变的构建器对象，不适合反序列化）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class VectorDeadLetterBatchTask {

    /** 任务类型：RETRY / ARCHIVE / REMOVE */
    public static final String TYPE_RETRY = "RETRY";

    /** 批量归档 */
    public static final String TYPE_ARCHIVE = "ARCHIVE";

    /** 批量物理删除 */
    public static final String TYPE_REMOVE = "REMOVE";

    /** 运行中 */
    public static final String STATUS_RUNNING = "RUNNING";

    /** 已完成（含部分失败） */
    public static final String STATUS_COMPLETED = "COMPLETED";

    /**
     * 【P2-29】对应的异步任务中心任务ID（{@code kb_async_task.task_id}）。
     *
     * <p>开关 {@code kb.vector.dl.use-async-task-center=true} 时才有值：
     * 老快照仍在 Redis（保留 7 天），任务中心的记录是持久化版本，两者通过该字段关联。</p>
     */
    private String asyncTaskId;

    /** 任务ID（UUID） */
    private String taskId;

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

    /** 跳过条数（非归档状态、已归档、记录不存在等） */
    private int skipped;

    /** 逐条结果明细（最多保留 resultLimit 条） */
    private List<BatchItemResult> results = new ArrayList<>();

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
    public static class BatchItemResult {

        /** 死信ID */
        private Long id;

        /** 文档ID */
        private Long docId;

        /** 是否实际执行了动作（false=被过滤/跳过） */
        private boolean executed;

        /** 是否成功 */
        private boolean success;

        /** 结果说明 */
        private String message;

        /**
         * 构造一条结果。
         *
         * @param id       死信ID
         * @param docId    文档ID
         * @param executed 是否执行
         * @param success  是否成功
         * @param message  说明
         */
        public BatchItemResult(Long id, Long docId, boolean executed, boolean success, String message) {
            this.id = id;
            this.docId = docId;
            this.executed = executed;
            this.success = success;
            this.message = message;
        }

        /** Jackson 反序列化需要 */
        public BatchItemResult() {
        }
    }
}
