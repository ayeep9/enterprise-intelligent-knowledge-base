package com.enterprise.kb.storage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 【P2-30】存储工厂：暴露"当前生效的存储实现"与类型信息。
 *
 * <p>本类不做运行时创建（实现类的装配由 {@link StorageConfig} 按 {@code kb.storage.type}
 * 在启动期完成，避免运行期两套实现同时存在造成状态不一致），
 * 只提供统一的读取入口：健康检查、启动日志与运维排查都从这里取"当前是谁在干活"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StorageFactory {

    private final ObjectStorageClient client;

    private final StorageProperties properties;

    /**
     * 当前生效的存储客户端。
     *
     * @return 存储客户端
     */
    public ObjectStorageClient current() {
        return client;
    }

    /**
     * 当前配置的存储类型（minio / seaweed / oss）。
     *
     * @return 类型
     */
    public String currentType() {
        return properties.getType();
    }

    /**
     * 当前存储的可读描述（日志与健康检查展示）。
     *
     * @return 形如 {@code minio endpoint=… bucket=…}
     */
    public String describe() {
        return properties.getType() + "(endpoint=" + properties.getEndpoint()
                + ", bucket=" + properties.getBucket() + ")";
    }
}
