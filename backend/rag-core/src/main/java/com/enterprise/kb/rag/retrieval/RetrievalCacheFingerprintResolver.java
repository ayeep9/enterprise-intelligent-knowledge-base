package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.model.ModelIdentityProvider;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 【P4-02】计算"本次检索生效的缓存指纹"。
 *
 * <p><b>为什么要单独一层</b>：指纹必须由<em>真正生效</em>的参数算出，而生效参数有两个来源——
 * 配置默认值，以及 P4-01 引入的请求级 {@code retrievalStrategy} 覆盖。把这段判定塞进
 * {@code CachedRetrievalService} 会让缓存组件反向依赖检索编排；塞进 {@code RetrievalProperties}
 * 又拿不到请求上下文。所以单独成一个解析器，缓存侧只做"拿到指纹就用、拿不到就当没有"。</p>
 *
 * <p><b>三种情况返回 null（= 不加指纹，key 与 P4-01 逐字一致）</b>：</p>
 * <ol>
 *   <li>P4-01 混合检索总开关关闭（{@code app.rag.retrieval.enabled=false}）：
 *       检索走的是 P3-16 存量链路，策略参数对结果没有影响，加指纹只会让缓存白白失效；</li>
 *   <li>指纹开关关闭（{@code app.rag.retrieval.cache.fingerprint-enabled=false}）：
 *       灰度回滚通道，必须能一键回到旧 key；</li>
 *   <li>计算过程抛异常：缓存是加速手段，指纹算不出来不应该阻断检索。</li>
 * </ol>
 *
 * <p>解析器无状态、不做缓存：配置和请求策略都可能随时变化，
 * 每次检索重算一次的成本是"一次哈希"，远小于一次 Redis 往返。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalCacheFingerprintResolver {

    private final RetrievalProperties properties;

    /**
     * 请求上下文里记录的检索策略（P4-01 的 {@link RetrievalDiagnostics}）。
     *
     * <p>用字段注入而不是构造器参数：{@code RetrievalDiagnostics} 是可选组件，
     * 且存量单测会手工 {@code new} 这个解析器，构造器上加参数会让那些用例全部失效。</p>
     */
    @Autowired(required = false)
    private RetrievalDiagnostics diagnostics;

    /**
     * 【P5-01】模型身份解析（provider / 模型 / 维度）。
     *
     * <p>同样是字段注入：{@code rag.model} 包里的组件在纯检索单测上下文里可能不存在，
     * 缺失时指纹退化为 P4-02 口径（不含模型因子），而不是让用例整体挂掉。</p>
     */
    @Autowired(required = false)
    private ModelIdentityProvider modelIdentityProvider;

    /**
     * 解析本次请求的缓存指纹。
     *
     * @return 指纹；返回 null 表示"不参与 key"（见类注释三种情况）
     */
    public RetrievalCacheFingerprint resolve() {
        try {
            if (properties == null || !properties.isEnabled()) {
                return null;
            }
            if (!properties.isCacheFingerprintEnabled()) {
                return null;
            }
            RetrievalStrategy effective = effectiveStrategy();
            ModelIdentityProvider.Identity identity = modelIdentity();
            return RetrievalCacheFingerprint.of(effective, properties.effectiveFusion(),
                    properties.safeThreshold(), properties.rerankActive(),
                    identity == null ? null : identity.embeddingProvider(),
                    identity == null ? null : identity.embeddingModel(),
                    identity == null ? 0 : identity.dimension(),
                    identity == null ? null : identity.rerankProvider(),
                    identity == null ? null : identity.rerankModel());
        } catch (RuntimeException ex) {
            log.warn("【P4-02】缓存指纹解析失败，本次按无指纹处理 | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 【P5-02】取"当前生效的全部缓存因子"对应的指纹对象，<b>不看</b> P4-01 混合检索总开关。
     *
     * <p><b>为什么不直接用 {@link #resolve()}</b>：{@code resolve()} 在
     * {@code app.rag.retrieval.enabled=false} 时返回 null（那时策略开关对结果无影响，
     * 加指纹只会让缓存白白失效）。但"因子参与缓存 key"这件事与那个开关无关——
     * 策略、融合方式、阈值、模型任何一个变了，结果就会变。P5-01 的 S1 实测正是踩在
     * "隔离栈默认总开关关闭 → 指纹恒 null → 切模型仍命中旧缓存"上。</p>
     *
     * <p>这里只认 {@code app.rag.retrieval.cache.fingerprint-enabled}：
     * 关掉它返回 null，调用方据此退回"无因子"口径（灰度回滚通道）。</p>
     *
     * @return 指纹；开关关闭或解析失败时返回 null
     */
    public RetrievalCacheFingerprint factorsFingerprint() {
        if (properties == null || !properties.isCacheFingerprintEnabled()) {
            return null;
        }
        try {
            RetrievalStrategy effective = effectiveStrategy();
            ModelIdentityProvider.Identity identity = modelIdentity();
            return RetrievalCacheFingerprint.of(effective, properties.effectiveFusion(),
                    properties.safeThreshold(), properties.rerankActive(),
                    identity == null ? null : identity.embeddingProvider(),
                    identity == null ? null : identity.embeddingModel(),
                    identity == null ? 0 : identity.dimension(),
                    identity == null ? null : identity.rerankProvider(),
                    identity == null ? null : identity.rerankModel());
        } catch (RuntimeException ex) {
            log.warn("【P5-02】缓存因子指纹解析失败，本次按无因子处理 | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 【P5-01】只算"模型因子"的摘要，供分层缓存 key 直接拼用。
     *
     * <p><b>为什么不复用 {@link #resolve()}</b>：{@code resolve()} 在 P4-01 总开关关闭时返回 null
     * （那时策略对结果无影响，加指纹纯属让缓存白白失效），但**模型因子与那个开关无关**——
     * 换 embedding 模型会改变向量本身，任何缓存都必须失效。P5-01 S1 实测就踩到这点：
     * 隔离栈默认 {@code app.rag.retrieval.enabled=false}，指纹恒为 null，
     * 于是"切模型仍命中旧缓存"。</p>
     *
     * <p>这里只认 {@code app.rag.retrieval.cache.fingerprint-enabled} 一个开关，
     * 关掉它与 P4-08 的 key 逐字一致（回滚通道）；模型身份解析失败返回 null（不加因子）。</p>
     *
     * @return 16 位十六进制摘要；null 表示本次 key 不追加模型因子
     */
    public String modelDigest() {
        if (properties == null || !properties.isCacheFingerprintEnabled()) {
            return null;
        }
        ModelIdentityProvider.Identity identity = modelIdentity();
        if (identity == null) {
            return null;
        }
        String material = "emb=" + identity.embeddingProvider() + ":" + identity.embeddingModel()
                + "@" + identity.dimension() + "|rerank=" + identity.rerankProvider() + ":"
                + identity.rerankModel();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception ex) {
            log.warn("【P5-01】模型因子摘要计算失败，本次 key 不含模型因子 | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 取生效模型身份；解析失败只降级为"无模型因子"，不影响指纹本身。
     *
     * @return 身份；无组件或解析异常时返回 null
     */
    private ModelIdentityProvider.Identity modelIdentity() {
        if (modelIdentityProvider == null) {
            return null;
        }
        try {
            return modelIdentityProvider.current();
        } catch (RuntimeException ex) {
            log.warn("【P5-01】模型身份解析失败，本次指纹不含模型因子 | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 取本次生效的检索策略：请求显式指定的优先，否则用配置默认。
     *
     * @return 策略；无请求上下文时返回配置默认
     */
    private RetrievalStrategy effectiveStrategy() {
        if (diagnostics != null) {
            RetrievalDiagnostics.Snapshot snapshot = diagnostics.peek();
            if (snapshot != null && snapshot.strategy() != null) {
                RetrievalStrategy requested = snapshot.strategy();
                if (requested.explicit()) {
                    return requested;
                }
            }
        }
        return properties.getStrategy() == null ? RetrievalStrategy.AUTO : properties.getStrategy();
    }
}
