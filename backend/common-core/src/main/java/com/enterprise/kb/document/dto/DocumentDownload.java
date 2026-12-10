package com.enterprise.kb.document.dto;

import java.io.InputStream;

/**
 * 文档下载流与元信息（后端代理下载用）。
 *
 * <p><b>为什么需要它</b>：预签名地址的 Host 取自 {@code kb.minio.endpoint}，
 * 容器化部署下是内部域名（{@code http://minio:9000}），宿主机浏览器解析不了；
 * 而预签名 URL 使用 SigV4（签名包含 Host），前端改写域名会直接 SignatureDoesNotMatch。
 * 因此改由后端把对象流回传给浏览器，浏览器只与后端同源交互。</p>
 *
 * <p>{@code stream} 由 Spring 的消息转换器在写响应后自动关闭，调用方无需（也不应）手工关闭。</p>
 *
 * @param fileName    原始文件名（用于 Content-Disposition）
 * @param contentType MIME 类型，可能为 null
 * @param fileSize    文件大小（字节），未知时为 0
 * @param stream      对象存储文件流
 * @author 企业智能知识库项目组
 */
public record DocumentDownload(String fileName, String contentType, long fileSize, InputStream stream) {
}
