package com.enterprise.kb.vector.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Embedding 配置，对应 {@code kb.embedding.*}。
 *
 * <p><b>provider 决定使用哪个实现</b>：</p>
 * <ul>
 *     <li>{@code hashing}：确定性哈希向量，<b>无需联网与密钥</b>，用于开发与自动化测试。
 *         它捕捉的是<b>字面重合度</b>而非语义相似度，因此检索结果"可预期但不智能"。</li>
 *     <li>{@code dashscope}：阿里云百炼 {@code text-embedding-v3}，真实语义向量，需要 API Key。</li>
 * </ul>
 * <p>切换只需改一行配置，业务代码与向量库结构都不受影响——向量维度在两种实现下都固定为 1024。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.embedding")
public class EmbeddingProperties {

    /** 实现类型：hashing（本地确定性）/ dashscope（云端真实模型） */
    private String provider = "hashing";

    /**
     * 向量维度。默认 1024：百炼 text-embedding-v3 与 BGE-M3 均支持该维度，
     * 保持一致可确保换模型时不必重建 Milvus 集合。
     */
    private int dimension = 1024;

    /** 模型名称（dashscope 使用） */
    private String model = "text-embedding-v3";

    /** API 基础地址（dashscope 使用，OpenAI 兼容模式） */
    private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    /** API Key；建议通过环境变量 KB_EMBEDDING_API_KEY 注入，不要写进仓库 */
    private String apiKey;

    /**
     * 单次请求的最大文本条数。
     * 百炼 text-embedding-v3 单次请求上限为 25 条（原生接口为 10），
     * 这里取 10 作为保守默认值，避免不同接入方式下踩限制。
     */
    private int batchSize = 10;

    /** 单次请求超时（秒） */
    private int timeoutSeconds = 60;

    /** 向量化失败后的最大重试次数（指数退避） */
    private int maxRetries = 2;
}
