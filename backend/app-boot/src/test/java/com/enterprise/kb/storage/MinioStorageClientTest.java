package com.enterprise.kb.storage;

import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import com.enterprise.kb.common.storage.StoredObjectInfo;
import com.enterprise.kb.common.storage.UploadPartInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对象存储适配层测试 —— 直接对接真实 MinIO。
 *
 * <p>使用独立的测试桶 {@code kb-documents-test}，并在测试类结束后清空，
 * 避免污染业务桶 {@code kb-documents}。</p>
 *
 * <p>S3 协议要求：除最后一片外，每个分片不得小于 5MB。因此多分片用例
 * 用「5MB + 1MB」两片来验证真实的分片合并。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = "kb.storage.bucket=kb-documents-test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class MinioStorageClientTest {

    private static final int FIVE_MB = 5 * 1024 * 1024;

    @Autowired
    private FileStorage fileStorage;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    @BeforeAll
    void setUp() {
        fileStorage.ensureBucket();
    }

    @AfterAll
    void tearDown() {
        wipeTestBucket();
    }

    @Test
    @DisplayName("ensureBucket 后存储桶应存在")
    void bucketShouldExist() throws Exception {
        fileStorage.ensureBucket();

        boolean exists = storageClient.bucketExists();
        assertThat(exists).isTrue();
    }

    @Test
    @DisplayName("直传对象后应能查询到，且元信息正确")
    void shouldPutAndStatObject() {
        String objectKey = "test/simple-" + System.nanoTime() + ".txt";
        byte[] content = "企业智能知识库系统 - 对象存储测试".getBytes(StandardCharsets.UTF_8);

        fileStorage.putObject(objectKey, new ByteArrayInputStream(content), content.length, "text/plain");

        assertThat(fileStorage.objectExists(objectKey)).isTrue();
        StoredObjectInfo info = fileStorage.statObject(objectKey);
        assertThat(info.size()).isEqualTo(content.length);
        assertThat(info.contentType()).startsWith("text/plain");

        fileStorage.removeObject(objectKey);
        assertThat(fileStorage.objectExists(objectKey)).isFalse();
    }

    @Test
    @DisplayName("查询不存在的对象应返回 false 而不是抛异常")
    void shouldReturnFalseForMissingObject() {
        assertThat(fileStorage.objectExists("test/not-exist-" + System.nanoTime())).isFalse();
    }

    @Test
    @DisplayName("预签名下载地址应包含桶名与对象键，并支持中文文件名")
    void shouldGeneratePresignedUrl() {
        String objectKey = "test/presigned-" + System.nanoTime() + ".pdf";
        byte[] content = "%PDF-1.4 fake".getBytes(StandardCharsets.UTF_8);
        fileStorage.putObject(objectKey, new ByteArrayInputStream(content), content.length, "application/pdf");

        String url = fileStorage.presignedGetUrl(objectKey, 600, "员工手册.pdf");

        assertThat(url).contains(storageProperties.getBucket());
        assertThat(url).contains(objectKey);
        // 中文文件名按 RFC 5987 编码，避免浏览器乱码
        assertThat(url).contains("filename%2A%3DUTF-8");
        fileStorage.removeObject(objectKey);
    }

    @Test
    @DisplayName("分片上传完整链路：初始化 → 传两片 → 查分片 → 合并 → 对象存在且大小正确")
    void shouldCompleteMultipartUpload() {
        String objectKey = "test/multipart-" + System.nanoTime() + ".bin";
        byte[] firstPart = randomBytes(FIVE_MB);
        byte[] secondPart = randomBytes(1024 * 1024);
        long totalSize = (long) firstPart.length + secondPart.length;

        String uploadId = fileStorage.initMultipartUpload(objectKey, "application/octet-stream");
        assertThat(uploadId).isNotBlank();

        fileStorage.uploadPart(objectKey, uploadId, 1, new ByteArrayInputStream(firstPart), firstPart.length);
        fileStorage.uploadPart(objectKey, uploadId, 2, new ByteArrayInputStream(secondPart), secondPart.length);

        List<UploadPartInfo> parts = fileStorage.listParts(objectKey, uploadId);
        assertThat(parts).hasSize(2);
        assertThat(parts).extracting(UploadPartInfo::partNumber).containsExactly(1, 2);
        assertThat(parts.get(0).etag()).isNotBlank();
        assertThat(parts.get(0).size()).isEqualTo(FIVE_MB);

        fileStorage.completeMultipartUpload(objectKey, uploadId);

        assertThat(fileStorage.objectExists(objectKey)).isTrue();
        assertThat(fileStorage.statObject(objectKey).size()).isEqualTo(totalSize);

        fileStorage.removeObject(objectKey);
    }

    @Test
    @DisplayName("中止分片上传后不应产生对象")
    void shouldAbortMultipartUpload() {
        String objectKey = "test/abort-" + System.nanoTime() + ".bin";
        byte[] part = randomBytes(FIVE_MB);

        String uploadId = fileStorage.initMultipartUpload(objectKey, "application/octet-stream");
        fileStorage.uploadPart(objectKey, uploadId, 1, new ByteArrayInputStream(part), part.length);
        assertThat(fileStorage.listParts(objectKey, uploadId)).hasSize(1);

        fileStorage.abortMultipartUpload(objectKey, uploadId);

        // 中止后对象不应存在；且中止操作本身不抛异常
        assertThat(fileStorage.objectExists(objectKey)).isFalse();
    }

    /**
     * 生成指定长度的随机字节（避免用全零数据，以便真实反映分片大小校验）。
     *
     * @param length 长度
     * @return 随机字节
     */
    private byte[] randomBytes(int length) {
        byte[] data = new byte[length];
        new Random(42).nextBytes(data);
        return data;
    }

    /**
     * 清空测试桶，保证测试可重复执行且不留残留对象。
     */
    private void wipeTestBucket() {
        try {
            String bucket = storageProperties.getBucket();
            List<String> keys = new ArrayList<>();
            keys.addAll(storageClient.listObjectKeys(null));
            for (String key : keys) {
                storageClient.delete(key);
            }
            if (!keys.isEmpty()) {
                System.out.println("[MinioStorageClientTest] 已清理测试对象 " + keys.size() + " 个");
            }
        } catch (Exception ex) {
            System.out.println("[MinioStorageClientTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
