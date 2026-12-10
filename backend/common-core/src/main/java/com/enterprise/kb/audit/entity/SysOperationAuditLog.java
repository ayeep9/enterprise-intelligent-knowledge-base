package com.enterprise.kb.audit.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-14】系统操作审计日志。
 *
 * <p><b>只写不改不删</b>：模块不提供任何修改/删除/物理清理接口，保证审计记录不可篡改。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("sys_operation_audit_log")
public class SysOperationAuditLog {

    /** 主键 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 操作人ID */
    private Long operatorId;

    /** 操作人名称（用户名/昵称） */
    private String operatorName;

    /** 操作时间 */
    private LocalDateTime operateTime;

    /** 操作IP */
    private String operateIp;

    /** 请求 UA */
    private String userAgent;

    /** 模块名称 */
    private String module;

    /** 操作类型 */
    private String action;

    /** 业务对象ID */
    private Long targetId;

    /** 业务对象名称 */
    private String targetName;

    /**
     * 【P2-20】所属知识库ID（冗余列）。
     *
     * <p>由切面在采集阶段自动提取，提取不到时为 NULL；存量历史记录同样为 NULL。
     * 之所以冗余而不联表：审计记录的对象可能已被物理删除，联表会查不到归属。</p>
     */
    private Long kbId;

    /** 【P2-20】所属文档ID（冗余列）；提取不到时为 NULL */
    private Long docId;

    /** 操作前快照（JSON，超长截断） */
    private String beforeSnapshot;

    /** 操作后快照（JSON，超长截断） */
    private String afterSnapshot;

    /** 操作结果：SUCCESS / FAIL */
    private String result;

    /** 错误信息 */
    private String errorMsg;

    /** 耗时（毫秒） */
    private Long durationMs;
}
