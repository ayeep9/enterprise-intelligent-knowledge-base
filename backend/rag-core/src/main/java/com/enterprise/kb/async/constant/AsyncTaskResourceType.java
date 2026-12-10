package com.enterprise.kb.async.constant;

import java.util.Arrays;
import java.util.List;

/**
 * 【P2-28】任务绑定的资源类型。
 *
 * <p>用来回答"这个任务作用于哪个资源"，从而在用户查询任务时做<b>数据权限校验</b>：
 * 有绑定就按该资源判权，没绑定（null）就是全局任务、仅管理员可见。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class AsyncTaskResourceType {

    /** 知识库：resource_id = kbId */
    public static final String KB = "KB";

    /** 文档：resource_id = docId（任务同时会记录 kbId，便于按库判权） */
    public static final String DOC = "DOC";

    /** 向量死信：resource_id = kbId */
    public static final String VECTOR_DL = "VECTOR_DL";

    private AsyncTaskResourceType() {
    }

    /**
     * 合法取值（用于创建时校验，避免写进无法判权的脏值）。
     *
     * @return 类型列表
     */
    public static List<String> all() {
        return Arrays.asList(KB, DOC, VECTOR_DL);
    }

    /**
     * 中文展示名（列表页直接展示）。
     *
     * @param type 类型
     * @return 展示名；null 返回"全局"
     */
    public static String displayName(String type) {
        if (type == null || type.isBlank()) {
            return "全局";
        }
        switch (type) {
            case KB:
                return "知识库";
            case DOC:
                return "文档";
            case VECTOR_DL:
                return "向量死信";
            default:
                return type;
        }
    }
}
