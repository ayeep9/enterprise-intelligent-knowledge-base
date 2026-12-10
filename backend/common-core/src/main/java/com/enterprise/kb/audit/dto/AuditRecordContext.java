package com.enterprise.kb.audit.dto;

import lombok.Getter;
import lombok.Setter;

/**
 * 【P2-14】审计记录上下文（AOP 采集 → 服务落库的载体）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class AuditRecordContext {

    /** 操作人ID（业务线程内采集） */
    private Long operatorId;

    /** 操作人名称（异步线程内解析） */
    private String operatorName;

    /** 操作IP */
    private String operateIp;

    /** 请求 UA */
    private String userAgent;

    /** 模块 */
    private String module;

    /** 操作类型 */
    private String action;

    /** 业务对象ID */
    private Long targetId;

    /** 业务对象名称 */
    private String targetName;

    /** 【P2-20】所属知识库ID（切面自动提取；提取失败为 null，不影响业务） */
    private Long kbId;

    /** 【P2-20】所属文档ID（切面自动提取；提取失败为 null，不影响业务） */
    private Long docId;

    /** 操作前快照 */
    private String beforeSnapshot;

    /** 操作后快照（方法返回值摘要） */
    private String afterSnapshot;

    /** 操作结果：SUCCESS / FAIL */
    private String result;

    /** 错误信息 */
    private String errorMsg;

    /** 耗时（毫秒） */
    private Long durationMs;
}
