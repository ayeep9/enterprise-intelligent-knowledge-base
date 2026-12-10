package com.enterprise.kb.audit.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.audit.entity.SysOperationAuditLog;

/**
 * 【P2-14】系统操作审计日志 Mapper（只提供写入与查询，不提供修改/删除）。
 *
 * @author 企业智能知识库项目组
 */
public interface SysOperationAuditLogMapper extends BaseMapper<SysOperationAuditLog> {
}
