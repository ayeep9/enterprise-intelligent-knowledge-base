package com.enterprise.kb.storage;

import com.enterprise.kb.common.storage.FileStorage;

import java.io.InputStream;
import java.util.List;

/**
 * 【P2-30】对象存储统一抽象接口（S3 通用能力，业务无感）。
 *
 * <p><b>为什么需要它</b>：此前业务只依赖 {@link FileStorage}，而唯一实现是 MinIO SDK。
 * MinIO 社区版已停更、AGPLv3 有商业传染风险，一旦要换 SeaweedFS / 阿里云 OSS / 腾讯 COS，
 * 必须改底层实现甚至业务代码。本接口把"对象存储"抽象成一组通用 S3 语义方法，
 * 业务层只认它，**切换存储 = 新增一个实现类 + 改一行 kb.storage.type**。</p>
 *
 * <p><b>与 {@link FileStorage} 的关系</b>：本接口<b>继承</b> {@code FileStorage}，
 * 因此既有的文档上传/下载/快照导出等业务代码一行不用改（它们注入的仍是 {@code FileStorage}，
 * 实际拿到的是本接口的实现）；同时额外提供需求指定的 5 个通用方法
 * （{@code upload / download / getPreviewUrl / delete / exist}）——它们以
 * <b>默认方法</b>映射到 {@code FileStorage} 的既有语义上，实现类只需实现一套方法，
 * 不存在"两套 API 各写一遍"的问题。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface ObjectStorageClient extends FileStorage {

    /**
     * 通用文件上传（需求指定的通用命名，等价于 {@link #putObject}）。
     *
     * @param objectKey   对象键
     * @param inputStream 输入流
     * @param size        字节数
     * @param contentType MIME 类型（可空）
     */
    default void upload(String objectKey, InputStream inputStream, long size, String contentType) {
        putObject(objectKey, inputStream, size, contentType);
    }

    /**
     * 通用文件下载（返回对象内容字节流，调用方负责关闭）。
     *
     * @param objectKey 对象键
     * @return 内容流
     */
    default InputStream download(String objectKey) {
        return getObject(objectKey);
    }

    /**
     * 通用临时预览链接（预签名地址，浏览器可直连存储读取）。
     *
     * @param objectKey     对象键
     * @param expireSeconds 有效期（秒）
     * @param downloadName  下载展示名（可空）
     * @return 预签名 URL
     */
    default String getPreviewUrl(String objectKey, int expireSeconds, String downloadName) {
        return presignedGetUrl(objectKey, expireSeconds, downloadName);
    }

    /**
     * 通用文件删除。
     *
     * @param objectKey 对象键
     */
    default void delete(String objectKey) {
        removeObject(objectKey);
    }

    /**
     * 通用存在性判断。
     *
     * @param objectKey 对象键
     * @return true=存在
     */
    default boolean exist(String objectKey) {
        return objectExists(objectKey);
    }

    /**
     * 列举对象键（S3 通用能力：ListObjectsV2，递归）。
     *
     * <p>主要供测试夹具清理与运维排查使用；
     * @param prefix 键前缀（可空=全部）
     * @return 对象键列表
     */
    List<String> listObjectKeys(String prefix);

    /**
     * 存储桶是否就绪（健康检查用：一次真实往返，桶不存在也算连通）。
     *
     * @return true=桶存在
     */
    boolean bucketExists();

    /**
     * 当前存储实现的可读描述（日志/健康检查展示，如 {@code minio://127.0.0.1:9000/kb-documents}）。
     *
     * @return 描述
     */
    default String describe() {
        return getClass().getSimpleName();
    }
}
