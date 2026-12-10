package com.enterprise.kb.common.storage;

import java.io.InputStream;
import java.util.List;

/**
 * 对象存储抽象。
 *
 * <p>文档模块只依赖本接口，不直接依赖 MinIO SDK。好处有二：</p>
 * <ul>
 *     <li>单元测试可注入内存实现，无需真实存储服务</li>
 *     <li>将来从 MinIO 迁到阿里云 OSS 时，只需新增一个实现类</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public interface FileStorage {

    /**
     * 确保存储桶存在（幂等）。
     */
    void ensureBucket();

    /**
     * 上传整个对象（小文件直传）。
     *
     * @param objectKey   对象键
     * @param inputStream 输入流
     * @param size        字节数
     * @param contentType MIME 类型，可为 null
     */
    void putObject(String objectKey, InputStream inputStream, long size, String contentType);

    /**
     * 判断对象是否存在。
     *
     * @param objectKey 对象键
     * @return true 表示存在
     */
    boolean objectExists(String objectKey);

    /**
     * 查询对象元信息。
     *
     * @param objectKey 对象键
     * @return 对象信息
     */
    StoredObjectInfo statObject(String objectKey);

    /**
     * 读取对象内容（文档解析时把文件流式读回）。
     *
     * <p><b>调用方负责关闭返回的流</b>——不关闭会泄漏底层 HTTP 连接。</p>
     *
     * @param objectKey 对象键
     * @return 对象内容流
     */
    InputStream getObject(String objectKey);

    /**
     * 删除对象。
     *
     * @param objectKey 对象键
     */
    void removeObject(String objectKey);

    /**
     * 生成预签名下载地址（前端凭此直连对象存储下载，不占用后端带宽）。
     *
     * @param objectKey     对象键
     * @param expireSeconds 有效期（秒）
     * @param downloadName  下载时展示的文件名，可为 null
     * @return 预签名 URL
     */
    String presignedGetUrl(String objectKey, int expireSeconds, String downloadName);

    /**
     * 初始化分片上传，返回上传ID。
     *
     * @param objectKey   对象键
     * @param contentType MIME 类型，可为 null
     * @return uploadId
     */
    String initMultipartUpload(String objectKey, String contentType);

    /**
     * 上传单个分片。
     *
     * @param objectKey   对象键
     * @param uploadId    上传ID
     * @param partNumber  分片序号，从 1 开始
     * @param inputStream 分片数据流
     * @param size        分片字节数
     * @return 分片 ETag
     */
    String uploadPart(String objectKey, String uploadId, int partNumber, InputStream inputStream, long size);

    /**
     * 查询已成功上传的分片列表（断点续传的依据）。
     *
     * @param objectKey 对象键
     * @param uploadId  上传ID
     * @return 已上传分片信息，按分片序号升序
     */
    List<UploadPartInfo> listParts(String objectKey, String uploadId);

    /**
     * 合并分片，完成分片上传。
     *
     * <p>实现内部会先 listParts 再合并，因此调用方无需自行维护 ETag 列表。</p>
     *
     * @param objectKey 对象键
     * @param uploadId  上传ID
     */
    void completeMultipartUpload(String objectKey, String uploadId);

    /**
     * 中止分片上传，清理已上传的分片。
     *
     * @param objectKey 对象键
     * @param uploadId  上传ID
     */
    void abortMultipartUpload(String objectKey, String uploadId);
}
