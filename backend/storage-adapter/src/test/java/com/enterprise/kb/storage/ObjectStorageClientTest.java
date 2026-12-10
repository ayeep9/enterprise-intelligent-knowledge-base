package com.enterprise.kb.storage;

import com.enterprise.kb.common.storage.StoredObjectInfo;
import com.enterprise.kb.common.storage.UploadPartInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P2-30】统一抽象接口语义单元测试。
 *
 * <p>验证需求指定的 5 个通用方法（upload / download / getPreviewUrl / delete / exist）
 * 通过默认方法正确映射到 {@code FileStorage} 既有语义——这是"业务代码零改动"的前提：
 * 业务仍调用原方法，新接口提供通用命名，两套入口行为一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-30：对象存储统一抽象接口")
@org.junit.jupiter.api.Tag("unit")
class ObjectStorageClientTest {

    @Test
    @DisplayName("TC-C1：5 个通用方法映射到既有语义（上传/下载/预览链接/删除/存在）")
    void shouldMapGenericMethodsToLegacySemantics() {
        RecordingClient client = new RecordingClient();
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);

        client.upload("k1", new ByteArrayInputStream(payload), payload.length, "text/plain");
        assertThat(client.lastPutKey).isEqualTo("k1");
        assertThat(client.lastPutSize).isEqualTo(payload.length);
        assertThat(client.lastContentType).isEqualTo("text/plain");

        assertThat(client.download("k1")).isNotNull();
        assertThat(client.lastGetKey).isEqualTo("k1");

        assertThat(client.getPreviewUrl("k1", 60, "a.txt")).isEqualTo("presigned:k1:60:a.txt");
        assertThat(client.exist("k1")).isTrue();

        client.delete("k1");
        assertThat(client.lastRemovedKey).isEqualTo("k1");
        assertThat(client.describe()).isEqualTo("recording");
    }

    @Test
    @DisplayName("TC-C2：未实现的存储类型在调用时明确报错，不静默写坏数据")
    void placeholderShouldFailLoudly() {
        StorageProperties properties = new StorageProperties();
        properties.setEndpoint("http://127.0.0.1:9000");
        properties.setBucket("kb-documents-test");

        for (ObjectStorageClient client : List.of(new SeaweedFsStorageClient(properties),
                new OssStorageClient(properties))) {
            try {
                client.upload("any", new ByteArrayInputStream(new byte[0]), 0, "text/plain");
                throw new AssertionError("未实现的存储实现不应静默成功");
            } catch (com.enterprise.kb.common.storage.StorageException ex) {
                assertThat(ex.getMessage()).contains("尚未接入");
            }
            try {
                client.listObjectKeys(null);
                throw new AssertionError("未实现的存储列举不应静默成功");
            } catch (com.enterprise.kb.common.storage.StorageException ex) {
                assertThat(ex.getMessage()).contains("尚未接入");
            }
        }
    }

    /** 记录调用的最小实现：只实现 FileStorage 语义，通用方法由接口默认方法提供 */
    private static final class RecordingClient implements ObjectStorageClient {

        private String lastPutKey;
        private long lastPutSize;
        private String lastContentType;
        private String lastGetKey;
        private String lastRemovedKey;

        @Override
        public void ensureBucket() {
        }

        @Override
        public void putObject(String objectKey, InputStream inputStream, long size, String contentType) {
            this.lastPutKey = objectKey;
            this.lastPutSize = size;
            this.lastContentType = contentType;
        }

        @Override
        public boolean objectExists(String objectKey) {
            return true;
        }

        @Override
        public StoredObjectInfo statObject(String objectKey) {
            return null;
        }

        @Override
        public InputStream getObject(String objectKey) {
            this.lastGetKey = objectKey;
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public void removeObject(String objectKey) {
            this.lastRemovedKey = objectKey;
        }

        @Override
        public String presignedGetUrl(String objectKey, int expireSeconds, String downloadName) {
            return "presigned:" + objectKey + ":" + expireSeconds + ":" + downloadName;
        }

        @Override
        public String initMultipartUpload(String objectKey, String contentType) {
            return "upload-id";
        }

        @Override
        public String uploadPart(String objectKey, String uploadId, int partNumber, InputStream in, long size) {
            return "etag";
        }

        @Override
        public List<UploadPartInfo> listParts(String objectKey, String uploadId) {
            return List.of();
        }

        @Override
        public void completeMultipartUpload(String objectKey, String uploadId) {
        }

        @Override
        public void abortMultipartUpload(String objectKey, String uploadId) {
        }

        @Override
        public List<String> listObjectKeys(String prefix) {
            return List.of();
        }

        @Override
        public boolean bucketExists() {
            return true;
        }

        @Override
        public String describe() {
            return "recording";
        }
    }
}
