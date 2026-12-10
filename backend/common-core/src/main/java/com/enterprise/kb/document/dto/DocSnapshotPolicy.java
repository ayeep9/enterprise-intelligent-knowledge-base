package com.enterprise.kb.document.dto;

/**
 * 【P2-23】文档快照策略（已解析的生效值）。
 *
 * <p>优先级：<b>知识库独立配置 &gt; 全局 yml 配置</b>。解析由
 * {@code DocSnapshotPolicyResolver} 完成，本对象只承载结果，便于在服务之间传递与写审计。</p>
 *
 * @param enabled        该知识库是否允许生成文档快照（false = 关闭，任何文档更新都不生成快照）
 * @param maxCountPerDoc 生效的单文档最大快照数
 * @param retainDays     生效的快照保留天数
 * @param kbCustomized   该知识库是否配置了独立值（供审计与运维排查"这条快照按谁的策略生成"）
 * @param source         生效来源：{@code KB}（知识库独立配置）/ {@code GLOBAL}（全局兜底）
 * @author 企业智能知识库项目组
 */
public record DocSnapshotPolicy(boolean enabled, int maxCountPerDoc, int retainDays,
                                boolean kbCustomized, String source) {

    /** 来源：知识库独立配置 */
    public static final String SOURCE_KB = "KB";

    /** 来源：全局兜底（知识库未配置，或知识库已不存在） */
    public static final String SOURCE_GLOBAL = "GLOBAL";

    /**
     * 生成审计用的策略标识（一行可读文本，便于在审计详情里直接看懂）。
     *
     * @return 形如 {@code source=KB, enabled=true, maxCountPerDoc=20, retainDays=180}
     */
    public String describe() {
        return "source=" + source + ", enabled=" + enabled
                + ", maxCountPerDoc=" + maxCountPerDoc + ", retainDays=" + retainDays;
    }
}
