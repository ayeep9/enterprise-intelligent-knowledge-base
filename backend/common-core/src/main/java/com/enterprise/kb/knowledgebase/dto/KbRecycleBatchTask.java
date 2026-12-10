package com.enterprise.kb.knowledgebase.dto;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 【P2-12】知识库回收站批量任务（Redis 持久化 + 进度查询响应）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class KbRecycleBatchTask {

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

    /** 跳过条数（未删除、已恢复、记录不存在等） */
    private int skipped;

    /** 逐条明细 */
    private List<KbRecycleItemResult> results = new ArrayList<>();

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
    public static class KbRecycleItemResult {

        /** 知识库ID */
        private Long kbId;

        /** 知识库名称 */
        private String name;

        /** 是否实际执行（false=幂等跳过） */
        private boolean executed;

        /** 是否成功 */
        private boolean success;

        /** 说明 */
        private String message;

        /**
         * 构造结果。
         *
         * @param kbId     知识库ID
         * @param name     名称
         * @param executed 是否执行
         * @param success  是否成功
         * @param message  说明
         */
        public KbRecycleItemResult(Long kbId, String name, boolean executed, boolean success, String message) {
            this.kbId = kbId;
            this.name = name;
            this.executed = executed;
            this.success = success;
            this.message = message;
        }

        /** Jackson 反序列化需要 */
        public KbRecycleItemResult() {
        }
    }
}
