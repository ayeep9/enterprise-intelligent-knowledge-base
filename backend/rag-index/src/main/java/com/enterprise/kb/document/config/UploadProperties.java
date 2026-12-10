package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 文件上传策略配置，对应 {@code kb.upload.*}。
 *
 * <p>把"允许什么格式、最大多大、分片多大"这类策略做成配置，
 * 将来调整无需改代码重新编译。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.upload")
public class UploadProperties {

    /** 允许上传的扩展名（小写，不含点） */
    private List<String> allowedExtensions = List.of(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "txt", "md", "csv", "json", "xml", "html", "htm", "rtf");

    /** 单文件最大字节数，默认 500MB */
    private long maxFileSize = 500L * 1024 * 1024;

    /** 默认分片大小，默认 5MB（S3 协议要求除最后一片外每片不小于 5MB） */
    private int defaultChunkSize = 5 * 1024 * 1024;

    /**
     * 分片上传阈值：文件大于该值才走分片上传，否则建议前端直传。
     * 默认 5MB。
     */
    private long multipartThreshold = 5L * 1024 * 1024;

    /** 分片上传任务有效期（小时），超时任务可被清理 */
    private int taskExpireHours = 24;

    /** 预签名下载地址默认有效期（秒） */
    private int presignedExpireSeconds = 3600;
}
