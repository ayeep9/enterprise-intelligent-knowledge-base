package com.enterprise.kb.cache;

import com.enterprise.kb.common.cache.RetrievalCacheGate;
import com.enterprise.kb.common.event.DocumentChunksChangedEvent;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 向量检索结果缓存（阶段8 能力②）。
 *
 * <p>缓存的是"某次检索请求 → 命中的切片列表"，目的是让高频重复问题不再重复付出
 * Embedding + 向量检索 + 回表 MySQL 的代价。</p>
 *
 * <p><b>三条设计原则</b>：</p>
 * <ol>
 *     <li><b>缓存是加速手段，不是数据来源</b>：任何 Redis 异常都降级为"未命中"，
 *         绝不让缓存故障影响检索本身；</li>
 *     <li><b>只缓存非空结果</b>：空结果通常意味着"资料还没入库/还没向量化"。
 *         如果把它缓存下来，用户刚上传完文档却仍然搜不到，且要等 TTL 过期才能恢复——
 *         这是最难解释的一类"缓存 bug"，用一条规则直接消灭；</li>
 *     <li><b>key 与"可见范围"绑定</b>：把解析后的知识库范围一起算进 key。
 *         若只用 userId 做 key，权限被回收后用户仍能命中缓存里的旧结果（越权读）；
 *         用范围做 key 则权限一变 key 就变，缓存天然失效。</li>
 * </ol>
 *
 * <p><b>失效策略：代际计数而不是 SCAN 删除</b>。文档切片变更时把代际号 +1，
 * 代际号参与 key 计算，于是所有旧 key 立刻"不可达"，随后各自按 TTL 自然过期。
 * 相比 {@code SCAN + DEL}：一次 INCR 就够了，不受 keyspace 大小影响，
 * 也不会因为阻塞式 KEYS 拖慢 Redis。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalCache {

    /** 代际号 key：切片变更时自增，使旧缓存整体失效 */
    private static final String GENERATION_KEY = "kb:cache:retrieval:generation";

    /** 【P6-07 D18】全局开关命中跳过的计数（与上层开关服务同名指标，标签 action=off_skip） */
    private static final String METRIC_CACHE_SWITCH = "app.rag.retrieval.cache_switch";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    /** 是否启用缓存 */
    @Value("${kb.cache.retrieval.enabled:true}")
    private boolean enabled;

    /** 缓存有效期（秒） */
    @Value("${kb.cache.retrieval.ttl-seconds:300}")
    private long ttlSeconds;

    /** 单次缓存的命中条数上限 */
    @Value("${kb.cache.retrieval.max-hits:20}")
    private int maxHits;

    /** key 前缀，便于用 SCAN 观察与人工清理 */
    @Value("${kb.cache.retrieval.key-prefix:kb:cache:retrieval:}")
    private String keyPrefix;

    /**
     * 构造缓存 key。
     *
     * <p>把可见范围、请求限定范围、查询文本、topK、相似度下限一起做规范化后取哈希：
     * ① 避免超长 key 与查询原文泄漏到 keyspace；② 参数不同必然不同 key，不需要额外的版本字段。</p>
     *
     * @param query          查询文本
     * @param accessibleKbIds 当前用户可见的知识库ID（已排序）
     * @param requestedKbIds 请求限定的知识库ID
     * @param topK           返回条数
     * @param minScore       相似度下限
     * @return 缓存 key；缓存关闭时返回 null
     */
    public String buildKey(String query, List<Long> accessibleKbIds, List<Long> requestedKbIds,
                           int topK, Double minScore) {
        return buildKey(query, accessibleKbIds, requestedKbIds, topK, minScore, null);
    }

    /**
     * 构造缓存 key（【P4-02】带检索策略指纹）。
     *
     * <p><b>指纹放在 material 的最末尾</b>，且为 null 时<em>不产生任何额外片段</em>——
     * 这样"关掉指纹"开关后算出的 key 与 P4-01 逐字相同，旧缓存立刻重新可用。
     * 如果把指纹无条件写进 key，回滚开关就等同于一次全量缓存失效。</p>
     *
     * @param query            查询文本
     * @param accessibleKbIds  当前用户可见的知识库ID（已排序）
     * @param requestedKbIds   请求限定的知识库ID
     * @param topK             返回条数
     * @param minScore         相似度下限
     * @param fingerprintDigest 检索策略指纹摘要（null / 空白表示不加指纹）
     * @return 缓存 key；缓存关闭时返回 null
     */
    public String buildKey(String query, List<Long> accessibleKbIds, List<Long> requestedKbIds,
                           int topK, Double minScore, String fingerprintDigest) {
        // 【P6-07 D18】两级开关：本地配置（kb.cache.retrieval.enabled）+ 全局总闸（运维开关）。
        // 只看本地配置会让"关掉全局开关后仍命中缓存"（T-002 D18 实测），所以总闸必须在这里兜底，
        // 这样任何绕过上层服务的调用路径也拿不到 key，读写都自然跳过。
        if (!RetrievalCacheGate.isEnabled()) {
            MetricsRegistry.increment(METRIC_CACHE_SWITCH, "action", "off_skip");
            // 【P6-10 D27】短路属于运维开关的生效证据，常规 INFO 级别必须可见（原 DEBUG 在默认级别下静默）。
            log.info("【P6-07 D18 CACHE_GLOBAL_OFF】全局检索缓存已关闭，查询级缓存跳过");
            log.debug("【P6-07 D18 CACHE_GLOBAL_OFF】跳过明细 | queryLen={}",
                    query == null ? 0 : query.length());
            return null;
        }
        if (!enabled) {
            return null;
        }
        String material = "gen=" + currentGeneration()
                + "|scope=" + join(accessibleKbIds)
                + "|req=" + join(requestedKbIds)
                + "|q=" + normalize(query)
                + "|topK=" + topK
                + "|min=" + (minScore == null ? "default" : String.format(Locale.ROOT, "%.4f", minScore));
        if (fingerprintDigest != null && !fingerprintDigest.isBlank()) {
            material = material + "|fp=" + fingerprintDigest;
        }
        return keyPrefix + sha256(material).substring(0, 32);
    }

    /**
     * 判断某个 key 当前是否存在（【P4-02】用于观测"旧口径缓存是否还在被命中"）。
     *
     * <p>只在缓存 miss 之后调用一次，属低频路径；任何异常都按"不存在"处理。</p>
     *
     * @param key 缓存 key（可为 null）
     * @return true 表示存在
     */
    public boolean exists(String key) {
        if (key == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(key));
        } catch (Exception ex) {
            log.debug("检索缓存存在性检查失败（按不存在处理） | 原因={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 读取缓存。
     *
     * @param key 缓存 key（{@link #buildKey} 的返回值，可为 null）
     * @return 命中内容；未命中或异常返回空
     */
    public Optional<CachedRetrieval> get(String key) {
        if (key == null) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, CachedRetrieval.class));
        } catch (Exception ex) {
            log.warn("检索缓存读取失败，按未命中处理 | key={} | 原因={}", key, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写入缓存。
     *
     * <p>空结果不写（见类注释第 2 条原则）。</p>
     *
     * @param key      缓存 key
     * @param response 检索响应
     */
    public void put(String key, SearchResponse response) {
        if (key == null || response == null || response.getHits() == null || response.getHits().isEmpty()) {
            return;
        }
        try {
            CachedRetrieval payload = CachedRetrieval.of(response, Math.max(1, maxHits));
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(payload),
                    Duration.ofSeconds(Math.max(1, ttlSeconds)));
        } catch (Exception ex) {
            // 写缓存失败只影响后续加速，不影响本次请求：记为 warn 而不是 error
            log.warn("检索缓存写入失败（忽略） | key={} | 原因={}", key, ex.getMessage());
        }
    }

    /**
     * 让全部检索缓存失效（切片变更时调用）。
     */
    public void invalidateAll() {
        try {
            Long generation = redisTemplate.opsForValue().increment(GENERATION_KEY);
            log.info("检索缓存已整体失效 | 新代际={}", generation);
        } catch (Exception ex) {
            // 失效失败只会让缓存多活一个 TTL，不影响正确性的下限（TTL 到期即失效）
            log.warn("检索缓存失效失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 监听文档切片变更，整体失效缓存。
     *
     * <p>复用阶段5 已有的事件：文档模块只广播"切片变了"，
     * 谁来清理（向量库 + 检索缓存）由各自的监听方决定，不产生反向依赖。</p>
     *
     * @param event 切片变更事件
     */
    @EventListener
    public void onDocumentChunksChanged(DocumentChunksChangedEvent event) {
        log.info("检测到文档切片变更，失效检索缓存 | documentId={} | kbId={} | 类型={}",
                event.documentId(), event.kbId(), event.type());
        invalidateAll();
    }

    /**
     * 读取当前代际号。
     *
     * @return 代际号；Redis 不可用时返回 0（退化为不失效，但缓存仍受 TTL 约束）
     */
    private String currentGeneration() {
        try {
            String value = redisTemplate.opsForValue().get(GENERATION_KEY);
            return value == null ? "0" : value;
        } catch (Exception ex) {
            log.debug("读取缓存代际失败 | 原因={}", ex.getMessage());
            return "0";
        }
    }

    /**
     * 规范化查询文本：大小写、连续空白、首尾空白统一，避免"看起来一样但 key 不同"。
     *
     * @param query 原文
     * @return 规范化文本
     */
    private String normalize(String query) {
        if (query == null) {
            return "";
        }
        return query.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    /**
     * 把 ID 列表拼成稳定字符串。
     *
     * @param ids ID 列表
     * @return 拼接结果
     */
    private String join(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return "-";
        }
        return ids.stream().distinct().sorted().map(String::valueOf).collect(Collectors.joining(","));
    }

    /**
     * 计算 SHA-256 十六进制摘要。
     *
     * @param text 文本
     * @return 摘要
     */
    private String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException ex) {
            // JDK 一定提供 SHA-256；真出现也只影响 key 长度，不影响正确性
            return Integer.toHexString(text.hashCode());
        }
    }

    /**
     * 缓存内容：整份检索结果的可序列化快照。
     *
     * <p>刻意缓存"整份响应"而不是"命中列表"：真实检索范围（与可见集合求交后的结果）、
     * provider、维度这些字段在命中缓存时无法重新推导，若只缓存命中列表，
     * 命中路径就得重复实现一遍范围解析逻辑——两处逻辑迟早会不一致。</p>
     *
     * @param provider      使用的 Embedding 实现标识
     * @param dimension     向量维度
     * @param searchedKbIds 真实检索范围
     * @param topK          请求条数
     * @param hits          命中项
     * @author 企业智能知识库项目组
     */
    public record CachedRetrieval(String provider, int dimension, List<Long> searchedKbIds, int topK,
                                  List<CachedHit> hits) {

        /**
         * 由检索响应构建。
         *
         * @param response 检索响应
         * @param maxHits  命中条数上限
         * @return 缓存内容
         */
        public static CachedRetrieval of(SearchResponse response, int maxHits) {
            List<CachedHit> hits = response.getHits().stream().limit(maxHits).map(CachedHit::of).toList();
            return new CachedRetrieval(response.getProvider(), response.getDimension(),
                    response.getSearchedKbIds(), response.getTopK(), hits);
        }

        /**
         * 还原为检索响应。
         *
         * @param query     原始查询文本
         * @param elapsedMs 本次（命中缓存）耗时
         * @return 检索响应
         */
        public SearchResponse toResponse(String query, long elapsedMs) {
            List<SearchHit> restored = hits == null ? List.of() : hits.stream().map(CachedHit::toHit).toList();
            return SearchResponse.builder()
                    .query(query)
                    .provider(provider)
                    .dimension(dimension)
                    .searchedKbIds(searchedKbIds)
                    .topK(topK)
                    .hitCount(restored.size())
                    .elapsedMs(elapsedMs)
                    .hits(restored)
                    .build();
        }
    }

    /**
     * 缓存内的命中项（只保留重建 {@link SearchHit} 所需字段）。
     *
     * <p>不直接序列化 {@code SearchHit}：它是 Lombok {@code @Builder} 生成的不可变类，
     * 没有无参构造，反序列化会失败；而且缓存结构一旦跟着展示型 DTO 变化就会整体失效。</p>
     *
     * @param chunkId    切片ID
     * @param chunkIndex 切片序号
     * @param score      相似度
     * @param content    正文
     * @param charStart  起始偏移
     * @param charEnd    结束偏移
     * @param docId      文档ID
     * @param docName    文档名
     * @param kbId       知识库ID
     * @param kbName     知识库名
     * @author 企业智能知识库项目组
     */
    public record CachedHit(Long chunkId, Integer chunkIndex, Float score, String content,
                            Integer charStart, Integer charEnd, Long docId, String docName,
                            Long kbId, String kbName) {

        /**
         * 由检索命中项构建。
         *
         * @param hit 命中项
         * @return 缓存项
         */
        public static CachedHit of(SearchHit hit) {
            return new CachedHit(hit.getChunkId(), hit.getChunkIndex(), hit.getScore(), hit.getContent(),
                    hit.getCharStart(), hit.getCharEnd(), hit.getDocId(), hit.getDocName(),
                    hit.getKbId(), hit.getKbName());
        }

        /**
         * 还原为检索命中项。
         *
         * @return 命中项
         */
        public SearchHit toHit() {
            return SearchHit.builder()
                    .chunkId(chunkId)
                    .chunkIndex(chunkIndex)
                    .score(score)
                    .content(content)
                    .charStart(charStart)
                    .charEnd(charEnd)
                    .docId(docId)
                    .docName(docName)
                    .kbId(kbId)
                    .kbName(kbName)
                    .build();
        }
    }
}
