package com.enterprise.kb.rag.retrieval;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * 【P4-02】检索缓存指纹：把"影响检索结果的策略参数"压成一个短摘要，参与缓存 key 计算。
 *
 * <p><b>为什么需要它</b>：P3-02 的检索缓存 key 只包含"查询文本 + 可见范围 + topK + minScore"，
 * 而 P4-01 之后同一条 query 在不同策略下结果可以完全不同（{@code MIX}+RRF 与 {@code BM25_ONLY}
 * 的命中集合、顺序、分数尺度都不一样）。key 里不含策略，就会出现
 * "切了融合方式却还在返回上一套结果"——这是最难解释的一类缓存 bug，因为它看起来像"新配置没生效"。</p>
 *
 * <p><b>为什么不直接把策略字符串拼进 key</b>：① 参数组合多（策略 × 融合 × 阈值 × 重排开关），
 * 直接拼会让 key 长到难以排查；② 阈值是浮点数，{@code 0.2} 与 {@code 0.2000000001} 会让 key 抖动，
 * 必须先用固定精度规范化；③ 策略名大小写/别名（{@code HYBRID} 与 {@code MIX}）必须先归一。
 * 因此这里做三件事：<b>归一化 → 规范化定点 → 取哈希</b>。</p>
 *
 * <p><b>版本号为什么在指纹里而不是 key 前缀</b>：指纹只在"指纹开关打开"时才参与 key，
 * 关闭时必须<em>逐字</em>回到 P4-01 的旧 key（否则灰度回滚会让所有缓存瞬间全部 miss，
 * 本该是"回退保护"的开关反而变成一次缓存雪崩）。所以版本标记跟着指纹走，
 * 而不是无条件写进 key 前缀。</p>
 *
 * <p>不可变值对象：{@code equals/hashCode} 覆盖全部因子，便于单测直接断言"参数变了指纹必须变"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@ToString
@EqualsAndHashCode
public final class RetrievalCacheFingerprint {

    /**
     * 指纹版本：新增因子时递增，旧 key 自然隔离（不需要额外的清理动作）。
     *
     * <p>v2 → v3（P5-01）：纳入模型因子。原因是 P4-08 接上模型层后，
     * "换 embedding 模型/provider"完全不体现在 key 里，TTL 内会继续返回旧模型算出来的
     * 向量结果——现象是"换了模型没效果"，比策略漂移更难解释。</p>
     */
    public static final int VERSION = 3;

    /** 因子缺省占位：null/空白统一记成它，避免 "null" vs "" 造成 key 抖动 */
    private static final String UNKNOWN = "-";

    /** 阈值参与哈希时保留的小数位：4 位足够区分业务阈值，又能吸收浮点抖动 */
    private static final String THRESHOLD_FORMAT = "%.4f";

    /** 归一化后的检索策略（例如 {@code MIX}） */
    private final String strategy;

    /** 归一化后的融合策略（例如 {@code RRF}） */
    private final String fusion;

    /** 重排相似度阈值（已按 4 位小数规范化） */
    private final double threshold;

    /** 重排是否启用 */
    private final boolean rerankEnabled;

    /** 【P5-01】生效的向量 provider（例如 {@code onnx-bge-m3}） */
    private final String embeddingProvider;

    /** 【P5-01】生效的向量模型标识（onnx 取模型文件名，远程取模型名） */
    private final String embeddingModel;

    /** 【P5-01】生效的向量维度；0 表示未知（不参与区分） */
    private final int dimension;

    /** 【P5-01】生效的重排 provider（{@code none} 表示未启用模型重排） */
    private final String rerankProvider;

    /** 【P5-01】生效的重排模型标识 */
    private final String rerankModel;

    private RetrievalCacheFingerprint(String strategy, String fusion, double threshold, boolean rerankEnabled,
                                      String embeddingProvider, String embeddingModel, int dimension,
                                      String rerankProvider, String rerankModel) {
        this.strategy = strategy;
        this.fusion = fusion;
        this.threshold = threshold;
        this.rerankEnabled = rerankEnabled;
        this.embeddingProvider = normalize(embeddingProvider);
        this.embeddingModel = normalize(embeddingModel);
        this.dimension = Math.max(0, dimension);
        this.rerankProvider = normalize(rerankProvider);
        this.rerankModel = normalize(rerankModel);
    }

    /**
     * 由"生效中的策略参数"构造指纹（P4-02 口径，不含模型因子）。
     *
     * <p>保留这个重载是为了"只关心策略"的调用方与存量用例；
     * 检索主链路请用带模型因子的重载（见 {@link #of(RetrievalStrategy, FusionStrategy, double, boolean, String, String, int, String, String)}）。</p>
     *
     * @param strategy      检索策略（可为 null，表示走配置默认）
     * @param fusion        融合策略（可为 null，表示走配置默认）
     * @param threshold     重排阈值（会被规范到 4 位小数，负数按 0 处理）
     * @param rerankEnabled 重排是否启用
     * @return 指纹
     */
    public static RetrievalCacheFingerprint of(RetrievalStrategy strategy, FusionStrategy fusion,
                                               double threshold, boolean rerankEnabled) {
        return of(strategy, fusion, threshold, rerankEnabled, null, null, 0, null, null);
    }

    /**
     * 【P5-01】由"生效策略 + 生效模型"构造指纹。
     *
     * @param strategy          检索策略（null 走默认）
     * @param fusion            融合策略（null 走默认）
     * @param threshold         重排阈值（规范到 4 位小数）
     * @param rerankEnabled     重排是否启用
     * @param embeddingProvider 向量 provider（null/空白记为 {@code -}）
     * @param embeddingModel    向量模型
     * @param dimension         向量维度（≤0 记为 0，表示未知）
     * @param rerankProvider    重排 provider
     * @param rerankModel       重排模型
     * @return 指纹
     */
    public static RetrievalCacheFingerprint of(RetrievalStrategy strategy, FusionStrategy fusion,
                                               double threshold, boolean rerankEnabled,
                                               String embeddingProvider, String embeddingModel, int dimension,
                                               String rerankProvider, String rerankModel) {
        RetrievalStrategy safeStrategy = strategy == null ? RetrievalStrategy.AUTO : strategy;
        FusionStrategy safeFusion = fusion == null ? FusionStrategy.RRF : fusion;
        double safeThreshold = Math.max(0.0D, Math.min(1.0D, threshold));
        return new RetrievalCacheFingerprint(safeStrategy.name(), safeFusion.name(),
                Double.parseDouble(String.format(Locale.ROOT, THRESHOLD_FORMAT, safeThreshold)),
                rerankEnabled, embeddingProvider, embeddingModel, dimension, rerankProvider, rerankModel);
    }

    /**
     * 由配置对象构造指纹（预热链路、无请求上下文时使用，等价"取全局配置"）。
     *
     * @param properties 检索配置
     * @return 指纹；配置为空时返回 null（调用方按"无指纹"处理）
     */
    public static RetrievalCacheFingerprint fromProperties(RetrievalProperties properties) {
        if (properties == null) {
            return null;
        }
        return of(properties.getStrategy(), properties.effectiveFusion(),
                properties.safeThreshold(), properties.rerankActive());
    }

    /**
     * 规范化后的指纹口径，用于日志：{@code MIX/RRF/t=0.2000/rerank=on}。
     *
     * <p>日志只打这个摘要，不打哈希原文——指纹哈希对排查没有信息量，
     * 而完整指纹在多 KB 并行时会把日志撑爆（E-10 的同类取舍）。</p>
     *
     * @return 摘要文本
     */
    public String summary() {
        return strategy + "/" + fusion + "/t=" + String.format(Locale.ROOT, THRESHOLD_FORMAT, threshold)
                + "/rerank=" + (rerankEnabled ? "on" : "off")
                + "/emb=" + embeddingProvider + ":" + embeddingModel + "@" + dimension
                + "/rerankModel=" + rerankProvider + ":" + rerankModel;
    }

    /**
     * 参与缓存 key 的短摘要（16 位十六进制）。
     *
     * <p>material 的字段顺序一旦发布就不要改——改顺序等价于换一套 key，
     * 会让"升级一个版本"变成"全量缓存失效"。新增因子只能追加在末尾。</p>
     *
     * @return 摘要；计算异常时退化为 {@link #summary()} 的哈希兜底文本
     */
    public String digest() {
        String material = "v=" + VERSION + "|strategy=" + strategy + "|fusion=" + fusion
                + "|t=" + String.format(Locale.ROOT, THRESHOLD_FORMAT, threshold)
                + "|rerank=" + rerankEnabled
                + "|emb=" + embeddingProvider + ":" + embeddingModel + "@" + dimension
                + "|rerankModel=" + rerankProvider + ":" + rerankModel;
        String hex = sha256(material);
        return hex.length() >= 16 ? hex.substring(0, 16) : hex;
    }

    /** null/空白统一成占位符，并去掉首尾空白：避免 " onnx " 与 "onnx" 生成两个 key */
    private static String normalize(String value) {
        if (value == null) {
            return UNKNOWN;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? UNKNOWN : trimmed;
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 在所有 JVM 上都存在；真出现也只能退化，不能让缓存把请求打挂
            return Integer.toHexString(material(text));
        }
    }

    private static int material(String text) {
        return text == null ? 0 : text.hashCode();
    }
}
