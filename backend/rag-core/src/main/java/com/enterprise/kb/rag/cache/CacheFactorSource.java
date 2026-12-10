package com.enterprise.kb.rag.cache;

import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprint;
import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprintResolver;
import com.enterprise.kb.rag.retrieval.RetrievalProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 【P5-02】检索缓存因子的<em>唯一</em>组装点。
 *
 * <p><b>为什么需要这个类</b>：P5-01 的 S1 实测暴露过一类真实事故——模型因子只加进了
 * P3-02 旧缓存路径，分层缓存（真正生效的那条）的 key 里没有，于是"换了 embedding 模型
 * 仍命中旧结果"。根因不是某个字段写错，而是<em>参与 key 的因子分散在两个类里各拼一段</em>：
 * {@code RagQueryService#cacheExtraHash} 拼配置指纹与模型摘要，
 * {@code RagLayeredCacheService#layeredKey} 再拼请求上下文。任何一处漏加，
 * 表现都是"缓存命中但结果不对"，而且不会报错。</p>
 *
 * <p>本类把"哪些因子参与 key、按什么顺序拼、怎么摘要"收成单一来源：</p>
 * <ul>
 *   <li>{@link #FACTOR_ORDER}：因子清单（顺序固定，<b>改顺序等于换 key</b>）；</li>
 *   <li>{@link #hashSource()}：有序拼接的原文（仅用于计算摘要与排查，不直接进 key）；</li>
 *   <li>{@link #extraHash()}：给旧口径缓存追加的摘要段（关指纹时返回空串）；</li>
 *   <li>{@link #layeredMaterial(String, String)}：分层缓存 key 的材质组装。</li>
 * </ul>
 *
 * <p><b>与 P4-02/P5-01 的关系</b>：因子全部来自 {@link RetrievalCacheFingerprint}（v3），
 * 本类不重新定义语义，只负责"取一次、拼一次"。指纹开关
 * （{@code app.rag.retrieval.cache.fingerprint-enabled}）关闭时本类输出空串，
 * key 与 P4-08 口径逐字一致——这是必须保留的回滚通道。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class CacheFactorSource {

    /**
     * 参与缓存 key 的因子清单（顺序即拼接顺序）。
     *
     * <p>单测用 {@code containsExactly} 钉死这份清单：后续新增"会影响检索结果"的配置时，
     * 必须先改这里，否则会重演"漏加一段因子 → 切配置仍命中旧缓存"的事故。</p>
     */
    public static final List<String> FACTOR_ORDER = List.of(
            "strategy", "fusion", "threshold", "rerankEnabled",
            "embeddingProvider", "embeddingModel", "dimension",
            "rerankProvider", "rerankModel");

    /** 摘要长度（与 P4-02 指纹保持同一口径，16 位十六进制足够避免碰撞且日志可读）。 */
    private static final int DIGEST_LENGTH = 16;

    private final RetrievalProperties properties;

    /**
     * 指纹解析器（可选组件）。
     *
     * <p>用字段注入而不是构造器参数：存量单测会手工 {@code new} 本类所在的协作对象，
     * 构造器加参数会让那些用例整体失效。</p>
     */
    @Autowired(required = false)
    private RetrievalCacheFingerprintResolver fingerprintResolver;

    /**
     * 构造器注入配置（与项目其它配置类一致，配置对象一定存在）。
     *
     * @param properties 检索配置
     */
    public CacheFactorSource(RetrievalProperties properties) {
        this.properties = properties;
    }

    /**
     * 指纹开关是否打开。
     *
     * <p>关闭时所有输出退化为空串，保证 key 回到"无指纹"口径。</p>
     *
     * @return true=参与 key
     */
    public boolean enabled() {
        return properties != null && properties.isCacheFingerprintEnabled();
    }

    /**
     * 当前生效的因子快照（因子名 → 值，顺序即 {@link #FACTOR_ORDER}）。
     *
     * @return 有序映射；关闭或解析失败时为空映射
     */
    public Map<String, String> factors() {
        Map<String, String> factors = new LinkedHashMap<>();
        RetrievalCacheFingerprint fingerprint = current();
        if (fingerprint == null) {
            return factors;
        }
        factors.put("strategy", fingerprint.getStrategy());
        factors.put("fusion", fingerprint.getFusion());
        factors.put("threshold", String.format(Locale.ROOT, "%.4f", fingerprint.getThreshold()));
        factors.put("rerankEnabled", fingerprint.isRerankEnabled() ? "on" : "off");
        factors.put("embeddingProvider", fingerprint.getEmbeddingProvider());
        factors.put("embeddingModel", fingerprint.getEmbeddingModel());
        factors.put("dimension", String.valueOf(fingerprint.getDimension()));
        factors.put("rerankProvider", fingerprint.getRerankProvider());
        factors.put("rerankModel", fingerprint.getRerankModel());
        return factors;
    }

    /**
     * 有序拼接的因子原文（用于计算摘要与线上排查）。
     *
     * <p>形如 {@code strategy=MIX|fusion=RRF|threshold=0.2000|rerankEnabled=on|
     * embeddingProvider=onnx-bge-m3|embeddingModel=bge-small-zh-v1.5.onnx|dimension=512|
     * rerankProvider=none|rerankModel=-}。</p>
     *
     * @return 原文；关闭或解析失败时返回空串
     */
    public String hashSource() {
        Map<String, String> factors = factors();
        if (factors.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (String name : FACTOR_ORDER) {
            if (builder.length() > 0) {
                builder.append('|');
            }
            builder.append(name).append('=').append(factors.getOrDefault(name, "-"));
        }
        return builder.toString();
    }

    /**
     * 给缓存 key 追加的摘要段（含前导 {@code -}，便于与旧口径字符串直接拼接）。
     *
     * @return 形如 {@code -1a2b3c4d5e6f7a8b}；关闭时返回空串
     */
    public String extraHash() {
        String source = hashSource();
        if (source.isEmpty()) {
            return "";
        }
        String digest = sha256Prefix(source);
        return digest == null ? "" : "-" + digest;
    }

    /**
     * 组装分层缓存 key 的材质：旧口径附加指纹 + 请求上下文。
     *
     * <p><b>为什么只剩这两段</b>：配置/模型因子已经通过 {@link #extraHash()} 进入了
     * {@code legacyExtraHash}（由 {@code RagQueryService} 拼好），这里再拼一次会让
     * 同一因子计算两遍——虽然不影响正确性，但会让 key 更难解释。本方法只负责
     * "把两段按固定顺序接起来"，把拼接规则从服务类里抽走。</p>
     *
     * @param legacyExtraHash 旧口径附加指纹（可空）
     * @param requestHash     请求上下文指纹（可空）
     * @return 材质字符串
     */
    public String layeredMaterial(String legacyExtraHash, String requestHash) {
        String legacy = legacyExtraHash == null ? "" : legacyExtraHash;
        String request = requestHash == null || requestHash.isBlank() ? "-" : requestHash;
        return legacy + "|" + request;
    }

    /**
     * 供日志使用的短摘要（不打全量因子原文，避免日志膨胀与敏感值外泄）。
     *
     * @return 形如 {@code MIX/RRF/t=0.2000/rerank=on/emb=onnx-bge-m3:bge-small-zh-v1.5.onnx@512}；
     *         关闭时返回 {@code disabled}
     */
    public String summary() {
        Map<String, String> factors = factors();
        if (factors.isEmpty()) {
            return "disabled";
        }
        return factors.get("strategy") + "/" + factors.get("fusion")
                + "/t=" + factors.get("threshold")
                + "/rerank=" + factors.get("rerankEnabled")
                + "/emb=" + factors.get("embeddingProvider") + ":" + factors.get("embeddingModel")
                + "@" + factors.get("dimension")
                + "/rerankModel=" + factors.get("rerankProvider") + ":" + factors.get("rerankModel");
    }

    /**
     * 取当前因子对应的指纹对象。
     *
     * @return 指纹；关闭、无解析器或解析失败时返回 null
     */
    private RetrievalCacheFingerprint current() {
        if (!enabled() || fingerprintResolver == null) {
            return null;
        }
        try {
            return fingerprintResolver.factorsFingerprint();
        } catch (RuntimeException ex) {
            // 指纹只影响"缓存准不准"，算不出来绝不能让检索失败
            log.warn("【P5-02】缓存因子解析失败，本次 key 不含因子 | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 计算 SHA-256 前 16 位十六进制。
     *
     * @param source 原文
     * @return 摘要；算法不可用时返回 null
     */
    private static String sha256Prefix(String source) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(source.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, DIGEST_LENGTH);
        } catch (Exception ex) {
            return null;
        }
    }
}
