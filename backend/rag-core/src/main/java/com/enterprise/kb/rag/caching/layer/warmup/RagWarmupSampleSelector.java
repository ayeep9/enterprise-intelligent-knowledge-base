package com.enterprise.kb.rag.caching.layer.warmup;

import com.enterprise.kb.rag.mapper.RagCacheWarmupMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 【P3-32】预热样本选取器。
 *
 * <p>样本来源直接复用 P3-08 的检索历史表 {@code kb_rag_query_history}（只读，不建表、不改表）：
 * 按“该知识库 + 时间窗 + status=success”聚合出最常被问的 query，取前 N 条。</p>
 *
 * <p>这里只做“去重 + 空白过滤 + 截断”，<b>不做 L1 判重</b>：判重需要 cache key 的上下文明细
 * （topK / minScore / 重排指纹 / 路由模式），那是预热服务手里的东西，放在这里会让选择器反向依赖
 * 缓存实现。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagWarmupSampleSelector {

    /** 默认回看天数。 */
    public static final int DEFAULT_WINDOW_DAYS = 7;

    /** 单条 query 的最大长度（过长的历史 query 不预热，避免把异常输入放大）。 */
    public static final int MAX_QUERY_LENGTH = 200;

    private final RagCacheWarmupMapper warmupMapper;

    /**
     * 选取某个知识库的高频 query。
     *
     * @param kbId       知识库 ID
     * @param maxSamples 样本上限
     * @param windowDays 回看天数（&le;0 用默认 7 天）
     * @return 去重后的 query 列表（可能为空）
     */
    public List<String> select(Long kbId, int maxSamples, Integer windowDays) {
        if (kbId == null || maxSamples <= 0) {
            return List.of();
        }
        int days = windowDays == null || windowDays <= 0 ? DEFAULT_WINDOW_DAYS : windowDays;
        LocalDateTime since = LocalDateTime.now().minusDays(days);
        List<String> hot;
        try {
            hot = warmupMapper.selectHotQueries(kbId, since, maxSamples);
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】读取高频 query 失败（本次预热跳过） | kbId={} | 原因={}",
                    kbId, ex.getMessage());
            return List.of();
        }
        return normalize(hot, maxSamples);
    }

    /**
     * 归一化样本：去空、截断、去重、限量。
     *
     * @param queries    原始 query
     * @param maxSamples 上限
     * @return 归一化结果
     */
    public List<String> normalize(List<String> queries, int maxSamples) {
        if (queries == null || queries.isEmpty() || maxSamples <= 0) {
            return List.of();
        }
        Set<String> distinct = new LinkedHashSet<>();
        for (String raw : queries) {
            if (raw == null) {
                continue;
            }
            String query = raw.trim();
            if (query.isEmpty() || query.length() > MAX_QUERY_LENGTH) {
                continue;
            }
            distinct.add(query);
            if (distinct.size() >= maxSamples) {
                break;
            }
        }
        return new ArrayList<>(distinct);
    }
}
