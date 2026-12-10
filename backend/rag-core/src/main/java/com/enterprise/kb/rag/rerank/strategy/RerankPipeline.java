package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 【P3-17】重排编排：把"融合结果 → 授权兜底 → 截断 → 按策略重排 → 降级"这条链固定在一处。
 *
 * <p><b>为什么要有编排层而不是让 HybridRetriever 直接调策略</b>：
 * 降级是有<b>层次</b>的——模型重排失败要退到分数加权（而不是直接退回融合顺序），
 * 分数加权再失败才退回融合顺序；指标还要按"根因"和"最终结果"分别打点。
 * 这些规则如果散在检索主流程里，主流程会被 try/catch 淹没，且下一个接入点必然写错。
 * 集中在这里后，主流程只剩一行"调编排层，拿结果"。</p>
 *
 * <p><b>降级矩阵</b>：</p>
 * <ul>
 *     <li>{@code model_rerank} 超时/报错 → 用 {@code score_weight} 的加权结果（若也失败 → 原始融合顺序）</li>
 *     <li>{@code score_weight} 报错（例如权重全 0）→ 原始融合顺序</li>
 *     <li>策略实现未注册 / 返回空 → 原始融合顺序</li>
 *     <li>任何异常都不向上抛：重排只是"让排序更好"，不该让检索失败</li>
 * </ul>
 *
 * <p><b>条数上限</b>：送入重排的候选按 {@code max-rerank-top-n} 截断。
 * 模型重排是"文本对 × 候选数"的远程调用，候选翻倍就是 token 与内存翻倍，
 * 不设上限时一次大 topK 检索就可能把堆打满。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RerankPipeline {

    /** 重排结果状态：降级（已回退到上一档排序） */
    public static final String STATUS_DOWNGRADE = "downgrade";

    private final RerankProperties properties;

    private final RerankStrategyFactory factory;

    private final RagRetrievalMetrics metrics;

    /** 【P3-18】已校验的配置快照（热刷新后这里的权重/上限立即生效；单测未注入时回退直读 properties） */
    @Autowired(required = false)
    private RerankConfigService configService;

    /**
     * 重排结果。
     *
     * @param chunks   最终用于下游的分片（重排成功=重排结果；降级=回退结果）
     * @param strategy 本次尝试的策略
     * @param status   结果状态（success / timeout / fail / downgrade / skipped）
     * @param costMs   耗时（毫秒）
     * @param reason   降级/跳过原因（成功时为 null）
     * @author 企业智能知识库项目组
     */
    public record Result(List<RagChunk> chunks, RerankStrategy strategy, String status, long costMs,
                         String reason) {

        /**
         * 是否真的发生了重排（用于日志与上层判断）。
         *
         * @return true=策略生效且成功
         */
        public boolean reordered() {
            return strategy != null && strategy != RerankStrategy.NONE
                    && RagMetricsConstant.STATUS_SUCCESS.equals(status);
        }
    }

    /**
     * 执行重排（含降级）。
     *
     * @param fusedChunkList RRF 融合后的候选分片
     * @param scope          已授权范围（含 query 与知识库范围）
     * @return 重排结果（chunks 永不为 null）
     */
    public Result apply(List<RagChunk> fusedChunkList, AuthorizedScope scope) {
        if (fusedChunkList == null || fusedChunkList.isEmpty()) {
            return new Result(List.of(), RerankStrategy.NONE, RagMetricsConstant.STATUS_SKIPPED, 0L, "无候选分片");
        }
        RerankConfig config = current();
        RerankStrategy strategy = config.effectiveStrategy();
        if (strategy == RerankStrategy.NONE) {
            // 开关关闭：一行重排逻辑都不进（连副本都不建），保证与 P3-16 完全等价
            return new Result(fusedChunkList, RerankStrategy.NONE, RagMetricsConstant.STATUS_SKIPPED, 0L,
                    "重排未开启");
        }

        AuthorizedScope effectiveScope = scope == null ? AuthorizedScope.of(null, List.of()) : scope;
        List<RagChunk> input = prepareInput(fusedChunkList, effectiveScope);
        if (input.isEmpty()) {
            return new Result(List.of(), strategy, RagMetricsConstant.STATUS_SKIPPED, 0L,
                    "候选分片不在授权范围内");
        }

        Optional<RerankService> service = factory.resolve(strategy);
        if (service.isEmpty()) {
            log.warn("【P3-17】重排策略未注册实现，跳过重排 | 策略={}", strategy.getCode());
            record(strategy, STATUS_DOWNGRADE, 0L, input.size(), input.size());
            return new Result(input, strategy, STATUS_DOWNGRADE, 0L, "策略实现未注册");
        }

        long startAt = System.currentTimeMillis();
        try {
            List<RagChunk> reranked = service.get().rerank(input, effectiveScope);
            long costMs = System.currentTimeMillis() - startAt;
            if (reranked == null || reranked.isEmpty()) {
                log.warn("【P3-17】重排返回空结果，降级为融合顺序 | 策略={} | 输入={}", strategy.getCode(),
                        input.size());
                record(strategy, STATUS_DOWNGRADE, costMs, input.size(), input.size());
                return new Result(input, strategy, STATUS_DOWNGRADE, costMs, "重排返回空结果");
            }
            List<RagChunk> output = limit(reranked, config.safeMaxRerankTopN());
            record(strategy, RagMetricsConstant.STATUS_SUCCESS, costMs, input.size(), output.size());
            log.info("【P3-17】重排完成 | traceId={} | 策略={} | 输入={} | 输出={} | 耗时={}ms | 首条分数 {}→{}",
                    traceId(), strategy.getCode(), input.size(), output.size(), costMs,
                    firstScore(input), firstScore(output));
            return new Result(output, strategy, RagMetricsConstant.STATUS_SUCCESS, costMs, null);
        } catch (RerankTimeoutException ex) {
            long costMs = System.currentTimeMillis() - startAt;
            // 超时单独打点：它是"慢"，与"坏"的处置方向不同
            record(strategy, RagMetricsConstant.STATUS_TIMEOUT, costMs, input.size(), 0);
            return degrade(strategy, input, effectiveScope, costMs, ex.getMessage());
        } catch (RuntimeException ex) {
            long costMs = System.currentTimeMillis() - startAt;
            record(strategy, RagMetricsConstant.STATUS_FAIL, costMs, input.size(), 0);
            return degrade(strategy, input, effectiveScope, costMs, ex.getMessage());
        }
    }

    /**
     * 降级：按策略选择上一档排序，并记录降级日志。
     *
     * <p><b>指标口径</b>：一次检索只记录<b>一个</b>终态（success / timeout / fail / downgrade），
     * 由调用方在失败分支先行记录触发原因（timeout / fail），此处不再重复计数，
     * 否则同一请求会在 {@code kb_rag_rerank_strategy_total} 里出现两条。</p>
     *
     * @param strategy 失败策略
     * @param input    送入重排的候选
     * @param scope    授权范围
     * @param costMs   已消耗耗时
     * @param reason   失败原因
     * @return 降级结果
     */
    private Result degrade(RerankStrategy strategy, List<RagChunk> input, AuthorizedScope scope,
                           long costMs, String reason) {
        List<RagChunk> fallback = applyFallback(strategy, input, scope);
        log.warn("【P3-17】重排降级 | traceId={} | 策略={} | 输入={} | 输出={} | 耗时={}ms | 原因={}",
                traceId(), strategy.getCode(), input.size(), fallback.size(), costMs, reason);
        return new Result(fallback, strategy, STATUS_DOWNGRADE, costMs, reason);
    }

    /**
     * 选择降级后的排序：模型重排优先退到分数加权，其余直接退到融合顺序。
     *
     * @param strategy 失败策略
     * @param input    送入重排的候选
     * @param scope    授权范围
     * @return 降级后的分片（失败时原样返回 input）
     */
    private List<RagChunk> applyFallback(RerankStrategy strategy, List<RagChunk> input,
                                         AuthorizedScope scope) {
        if (strategy == RerankStrategy.MODEL_RERANK) {
            Optional<RerankService> weighted = factory.resolve(RerankStrategy.SCORE_WEIGHT);
            if (weighted.isPresent()) {
                try {
                    List<RagChunk> fallback = weighted.get().rerank(input, scope);
                    if (fallback != null && !fallback.isEmpty()) {
                        return limit(fallback, current().safeMaxRerankTopN());
                    }
                } catch (RuntimeException ex) {
                    log.warn("【P3-17】模型重排降级到分数加权时再次失败，回退融合顺序 | 原因={}",
                            ex.getMessage());
                }
            }
        }
        return input;
    }

    /**
     * 预处理候选：授权范围兜底过滤 + 上限截断（保持原顺序）。
     *
     * @param source 融合结果
     * @param scope  授权范围
     * @return 可送入重排的候选
     */
    private List<RagChunk> prepareInput(List<RagChunk> source, AuthorizedScope scope) {
        int max = current().safeMaxRerankTopN();
        List<RagChunk> filtered = new ArrayList<>(Math.min(source.size(), max));
        for (RagChunk chunk : source) {
            if (!scope.allows(chunk.getKbId())) {
                // 越权分片绝不进重排：模型只会把"它看到的东西"排序，不会替我们做权限判断
                continue;
            }
            filtered.add(chunk);
            if (filtered.size() >= max) {
                break;
            }
        }
        return filtered;
    }

    /**
     * 截断到上限。
     *
     * @param chunks 分片
     * @param max    上限
     * @return 截断后的分片
     */
    private List<RagChunk> limit(List<RagChunk> chunks, int max) {
        return chunks.size() <= max ? List.copyOf(chunks) : List.copyOf(chunks.subList(0, max));
    }

    /**
     * 当前生效配置：优先读已校验快照，未注入时回退直读配置 Bean。
     *
     * @return 配置（永不为 null）
     */
    private RerankConfig current() {
        return configService != null ? configService.current() : RerankConfig.from(properties);
    }

    /**
     * 记录重排指标（埋点异常一律忽略，不影响检索返回）。
     *
     * @param strategy 策略
     * @param status   状态
     * @param costMs   耗时
     * @param inSize   输入条数
     * @param outSize  输出条数
     */
    private void record(RerankStrategy strategy, String status, long costMs, int inSize, int outSize) {
        if (metrics == null || strategy == null) {
            return;
        }
        try {
            metrics.recordRerank(strategy.getCode(), status, costMs, inSize, outSize);
        } catch (RuntimeException ex) {
            log.warn("【P3-17】重排埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 首条分数（日志用）。
     *
     * @param chunks 分片
     * @return 首条分数（空列表为 null）
     */
    private Double firstScore(List<RagChunk> chunks) {
        return chunks == null || chunks.isEmpty() ? null : chunks.get(0).getScore();
    }

    /**
     * 当前链路追踪 ID（P3-14 链路日志约定）。
     *
     * @return traceId（无则为 null）
     */
    private String traceId() {
        return MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
    }
}
