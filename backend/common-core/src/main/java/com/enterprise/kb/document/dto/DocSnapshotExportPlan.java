package com.enterprise.kb.document.dto;

import com.enterprise.kb.document.entity.KbDocSnapshot;

/**
 * 【P2-24】快照导出计划（"先校验与定名，再流式写正文"的载体）。
 *
 * <p>为什么要拆成两步：HTTP 响应头（尤其是 {@code Content-Disposition} 里的文件名）
 * 必须在写第一个字节<b>之前</b>确定，而校验（快照是否存在、有无知识库读权限、
 * 文档归属是否一致）可能失败并需要返回统一错误体。因此先 {@code prepare} 出计划（含文件名与统计），
 * 控制器设置响应头后再调用 {@code write} 流式写内容。</p>
 *
 * @param fileName      下载文件名（已做 ASCII 安全处理）
 * @param contentType   内容类型（text/markdown 或 application/zip）
 * @param snapshotCount 本次导出的快照条数（单个导出为 1）
 * @param snapshot      单快照导出时携带的快照实体（打包导出为 null）
 * @author 企业智能知识库项目组
 */
public record DocSnapshotExportPlan(String fileName, String contentType, int snapshotCount,
                                    KbDocSnapshot snapshot) {

    /** markdown 内容类型 */
    public static final String CONTENT_TYPE_MARKDOWN = "text/markdown;charset=UTF-8";

    /** zip 内容类型 */
    public static final String CONTENT_TYPE_ZIP = "application/zip";
}
