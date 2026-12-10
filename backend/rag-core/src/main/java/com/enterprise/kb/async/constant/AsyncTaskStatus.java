package com.enterprise.kb.async.constant;

import java.util.Arrays;
import java.util.List;

/**
 * 【P2-26】异步任务状态常量与流转判定。
 *
 * <p>流转：{@code PENDING → RUNNING → SUCCESS/FAILED/CANCELLED}；终态不可再变更（取消幂等的基础）。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class AsyncTaskStatus {

    /** 待执行（已创建、尚未被调度） */
    public static final String PENDING = "PENDING";

    /** 运行中 */
    public static final String RUNNING = "RUNNING";

    /** 成功（允许存在失败条目：只要有失败即 FAILED，见服务层口径说明） */
    public static final String SUCCESS = "SUCCESS";

    /** 失败（存在失败条目或整体异常） */
    public static final String FAILED = "FAILED";

    /** 已取消 */
    public static final String CANCELLED = "CANCELLED";

    private AsyncTaskStatus() {
    }

    /**
     * 是否为终态（终态任务不再接受进度更新与新取消请求）。
     *
     * @param status 状态
     * @return true=终态
     */
    public static boolean isTerminal(String status) {
        return SUCCESS.equals(status) || FAILED.equals(status) || CANCELLED.equals(status);
    }

    /**
     * 是否可取消（仅未结束的任务）。
     *
     * @param status 状态
     * @return true=可取消
     */
    public static boolean cancellable(String status) {
        return PENDING.equals(status) || RUNNING.equals(status);
    }

    /**
     * 全部状态值（用于参数校验与前端下拉）。
     *
     * @return 状态列表
     */
    public static List<String> all() {
        return Arrays.asList(PENDING, RUNNING, SUCCESS, FAILED, CANCELLED);
    }
}
