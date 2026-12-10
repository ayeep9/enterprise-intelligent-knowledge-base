package com.enterprise.kb.async.constant;

import java.util.Arrays;
import java.util.List;

/**
 * 【P2-26】异步任务类型。
 *
 * <p>本次只接入"文档批量恢复""文档批量永久删除"两个存量操作；
 * 其余类型先登记为常量，供后续把存量异步任务（快照全量重算、巡检等）逐步接入时复用同一套记录与页面。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class AsyncTaskType {

    /** 文档批量恢复 */
    public static final String DOC_BATCH_RESTORE = "DOC_BATCH_RESTORE";

    /** 文档批量永久删除 */
    public static final String DOC_BATCH_PURGE = "DOC_BATCH_PURGE";

    /** 知识库计数全量重算（P2-27 接入） */
    public static final String KB_COUNT_RECALC = "KB_COUNT_RECALC";

    /** 知识库计数巡检（P2-27 接入） */
    public static final String KB_COUNT_INSPECT = "KB_COUNT_INSPECT";

    /** 【P2-29】向量死信批量任务（重试/归档/物理删除，子类型见任务上下文） */
    public static final String VECTOR_DL_BATCH = "VECTOR_DL_BATCH";

    /** 审计巡检（预留，尚未接入） */
    public static final String AUDIT_INSPECT = "AUDIT_INSPECT";

    /** 快照全量重算（预留，尚未接入） */
    public static final String SNAPSHOT_RECALC = "SNAPSHOT_RECALC";

    private AsyncTaskType() {
    }

    /**
     * 可序列化到任务记录的类型集合（用于接口筛选参数校验）。
     *
     * @return 类型列表
     */
    public static List<String> all() {
        return Arrays.asList(DOC_BATCH_RESTORE, DOC_BATCH_PURGE, KB_COUNT_RECALC, KB_COUNT_INSPECT,
                VECTOR_DL_BATCH, AUDIT_INSPECT, SNAPSHOT_RECALC);
    }

    /**
     * 类型的中文展示名（列表页直接展示，避免前端硬编码映射）。
     *
     * @param type 类型
     * @return 展示名（未知类型原样返回）
     */
    public static String displayName(String type) {
        if (type == null) {
            return "-";
        }
        switch (type) {
            case DOC_BATCH_RESTORE:
                return "文档批量恢复";
            case DOC_BATCH_PURGE:
                return "文档批量永久删除";
            case KB_COUNT_RECALC:
                return "知识库计数全量重算";
            case KB_COUNT_INSPECT:
                return "知识库计数巡检";
            case VECTOR_DL_BATCH:
                return "向量死信批量任务";
            case AUDIT_INSPECT:
                return "审计巡检";
            case SNAPSHOT_RECALC:
                return "快照全量重算";
            default:
                return type;
        }
    }

    /**
     * 类型的一句话说明（任务详情页展示，帮助使用者理解这个任务在做什么）。
     *
     * @param type 类型
     * @return 说明（未知类型返回空串）
     */
    public static String description(String type) {
        if (type == null) {
            return "";
        }
        switch (type) {
            case DOC_BATCH_RESTORE:
                return "把回收站中的文档批量恢复到原知识库，并校正所属知识库的文档计数。";
            case DOC_BATCH_PURGE:
                return "把回收站中的文档元数据批量永久删除（保留切片、向量与对象存储原始文件）。";
            case KB_COUNT_RECALC:
                return "按知识库逐个重算文档/切片计数，修正数据库、Redis 与真实存活行数之间的偏差。";
            case KB_COUNT_INSPECT:
                return "巡检各知识库计数是否与真实存活行数一致，发现偏差时记录并告警。";
            case VECTOR_DL_BATCH:
                return "对向量删除死信批量执行重试/归档/物理删除（子类型见任务详情）；底层处理逻辑与老链路完全一致。";
            case AUDIT_INSPECT:
                return "审计日志巡检（预留类型，尚未接入）。";
            case SNAPSHOT_RECALC:
                return "快照全量重算（预留类型，尚未接入）。";
            default:
                return "";
        }
    }
}
