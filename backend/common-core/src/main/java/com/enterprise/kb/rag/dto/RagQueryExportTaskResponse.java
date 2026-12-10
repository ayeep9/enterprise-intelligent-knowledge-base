package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P3-15】导出任务结果（提交接口返回）。
 *
 * <p><b>为什么返回 {@code exportId} 而不是 MinIO 地址</b>：前端永远走
 * {@code /api/rag/query-export/{exportId}/download} 下载，MinIO 端点、桶名、
 * 预签名 URL 一律不出后端——既避免把存储拓扑暴露出去，也让"过期/越权"校验
 * 留在服务端。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQueryExportTaskResponse {

    /** 导出任务ID（下载凭据；随机生成，不可枚举） */
    private String exportId;

    /** 下载展示文件名（含 traceId 与时间戳） */
    private String fileName;

    /** 导出行数 */
    private Integer rowCount;

    /** 文件字节数 */
    private Long byteSize;

    /** 生成时间 */
    private LocalDateTime createdAt;

    /** 过期时间（到期后下载返回 30022） */
    private LocalDateTime expiresAt;

    /** 下载接口路径（相对，前端直接拼 baseURL） */
    private String downloadUrl;
}
