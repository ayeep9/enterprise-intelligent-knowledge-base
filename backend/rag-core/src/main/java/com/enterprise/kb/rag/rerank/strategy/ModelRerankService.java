package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.model.ModelClientFactory;
import com.enterprise.kb.rag.model.ModelUnavailableException;
import com.enterprise.kb.rag.model.RerankClient;
import com.enterprise.kb.rag.model.RerankItem;
import com.enterprise.kb.rag.rerank.RagRerankClient;
import com.enterprise.kb.rag.rerank.RagRerankProperties;
import com.enterprise.kb.rag.rerank.RagRerankResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 【P3-17】模型重排：把"查询 + 候选正文"成对送进远程 rerank 模型，用模型分重排。
 *
 * <p><b>复用而不是重造</b>：HTTP 调用直接复用 P3-03 的 {@link RagRerankClient}
 * （Spring {@code RestClient} 原生实现，无任何第三方 rerank SDK），
 * endpoint / model / api-key 也复用 {@code kb.rag.rerank.*}——
 * 同一套模型服务没有理由配两遍，配两遍只会出现"改了 A 没改 B"的经典事故。</p>
 *
 * <p><b>异步 + 独立超时</b>：调用跑在 {@link RerankExecutor} 上，由本类用
 * {@code future.get(超时)} 控制等待，超时立刻 {@code cancel(true)}。
 * 直接在检索线程里同步等 HTTP 的话，"超时"只能靠客户端的读超时，
 * 一旦客户端配错就是无限期挂住整条检索链路。</p>
 *
 * <p><b>批量</b>：候选按 {@code model-batch-size} 分批调用，单批内的 index 会加上批偏移量，
 * 避免"第二批的第 0 条"被误当成"全局第 0 条"。</p>
 *
 * <p><b>模型分不做裁剪</b>：不同模型的分数区间不统一（有的给 logits，有的给 [0,1] 概率），
 * 裁剪会掩盖模型选型问题。这里原样写入 {@code score}，由调用方决定怎么用。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ModelRerankService implements RerankService {

    /** 远程重排客户端（P3-03，原生 RestClient） */
    private final RagRerankClient client;

    /** P3-03 模型配置（endpoint / model / api-key） */
    private final RagRerankProperties rerankProperties;

    /** P3-17 策略配置（超时 / 批大小） */
    private final RerankProperties properties;

    /** 重排线程池（带 SecurityContext 传播） */
    private final RerankExecutor executor;

    /**
     * 【P3-18】已校验的配置快照：热刷新后超时/批大小立即按新值生效。
     *
     * <p>字段注入而非构造器：P3-17 单测直接 {@code new ModelRerankService(...)} 四参构造，
     * 不注入时回退直读 properties，存量用例零改动。</p>
     */
    @Autowired(required = false)
    private RerankConfigService configService;

    /**
     * 【P4-08】模型层工厂：有实现时走本地 ONNX / Ollama / 远程兼容接口，
     * 没有时保留 P3-03 的 HTTP 路径。
     *
     * <p>字段注入而不是构造器参数：P3-17 的单测直接四参 new 本类，
     * 加构造器参数会让 20+ 条存量用例编译失败。</p>
     */
    @Autowired(required = false)
    private ModelClientFactory modelClientFactory;

    /** 【P4-08】模型层埋点（可选） */
    @Autowired(required = false)
    private RagRetrievalMetrics modelMetrics;

    /**
     * 单条候选的模型分。
     *
     * @param chunk 候选分片
     * @param score 模型分
     */
    private record Scored(RagChunk chunk, double score) {
    }

    @Override
    public List<RagChunk> rerank(List<RagChunk> fusedChunkList, AuthorizedScope scope) {
        if (fusedChunkList == null || fusedChunkList.isEmpty()) {
            return List.of();
        }
        RerankClient directClient = modelClient();
        if (directClient == null && !rerankProperties.configured()) {
            throw new RerankDegradedException("模型重排不可用：kb.rag.rerank.endpoint 未配置"
                    + "（也未启用 app.rag.model.rerank-provider 的本地实现）");
        }
        String query = scope == null ? "" : scope.safeQuery();
        long timeoutMs = current().safeModelTimeoutMs();
        List<RagChunk> candidates = List.copyOf(fusedChunkList);

        CompletableFuture<List<RagChunk>> future = executor.submit(() -> callModel(query, candidates));
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            // 必须取消：否则慢调用会继续占着线程池，后面每一次检索都排队
            future.cancel(true);
            throw new RerankTimeoutException(
                    "模型重排超时（阈值=" + timeoutMs + "ms，候选=" + candidates.size() + "）");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            throw new RerankDegradedException("模型重排调用失败：" + cause.getMessage(), cause);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RerankDegradedException("模型重排被中断");
        }
    }

    @Override
    public RerankStrategy strategy() {
        return RerankStrategy.MODEL_RERANK;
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
     * 分批调用模型并合并分数（在重排线程池中执行）。
     *
     * @param query      用户查询
     * @param candidates 候选分片（已截断到上限）
     * @return 按模型分降序的分片
     */
    private List<RagChunk> callModel(String query, List<RagChunk> candidates) {
        int batchSize = current().safeModelBatchSize();
        List<Scored> scored = new ArrayList<>(candidates.size());
        RerankClient directClient = modelClient();
        for (int from = 0; from < candidates.size(); from += batchSize) {
            int to = Math.min(from + batchSize, candidates.size());
            List<RagChunk> batch = candidates.subList(from, to);
            List<String> documents = batch.stream().map(RagChunk::getContent).toList();
            if (directClient != null) {
                scoreWithModelClient(directClient, query, batch, documents, scored);
                continue;
            }
            RagRerankResponse response = client.rerank(query, documents, documents.size());
            List<RagRerankResponse.Result> results =
                    response == null ? List.of() : response.effectiveResults();
            for (RagRerankResponse.Result result : results) {
                Integer index = result.getIndex();
                Double score = result.effectiveScore();
                if (index == null || index < 0 || index >= batch.size() || score == null) {
                    continue;
                }
                scored.add(new Scored(batch.get(index), score));
            }
        }
        if (scored.isEmpty()) {
            throw new RerankDegradedException("模型返回空结果（候选=" + candidates.size() + "）");
        }
        // 稳定排序：模型分相同时保留融合阶段次序
        scored.sort(Comparator.comparingDouble(Scored::score).reversed());
        List<RagChunk> ranked = new ArrayList<>(scored.size());
        for (Scored item : scored) {
            ranked.add(withScore(item.chunk(), item.score()));
        }
        return ranked;
    }

    /**
     * 【P4-08】用模型层客户端给一批候选打分。
     *
     * @param directClient 模型层客户端
     * @param query        用户查询
     * @param batch        候选分片
     * @param documents    候选正文
     * @param scored       结果收集器
     */
    private void scoreWithModelClient(RerankClient directClient, String query, List<RagChunk> batch,
                                      List<String> documents, List<Scored> scored) {
        long start = System.currentTimeMillis();
        try {
            List<RerankItem> items = directClient.rerank(query, documents, -1.0d);
            for (RerankItem item : items) {
                int index = item.index();
                if (index < 0 || index >= batch.size()) {
                    continue;
                }
                scored.add(new Scored(batch.get(index), item.score()));
            }
            recordModelOutcome(directClient, "success", System.currentTimeMillis() - start);
        } catch (ModelUnavailableException e) {
            String outcome = e.getMessage() != null && e.getMessage().contains("超时") ? "timeout" : "fail";
            recordModelOutcome(directClient, outcome, System.currentTimeMillis() - start);
            throw new RerankDegradedException("模型重排不可用：" + e.getMessage(), e);
        } catch (RuntimeException e) {
            recordModelOutcome(directClient, "fail", System.currentTimeMillis() - start);
            throw new RerankDegradedException("模型重排调用失败：" + e.getMessage(), e);
        }
    }

    /**
     * 【P4-08】取模型层重排客户端（未注入工厂或 provider=none 时返回 null）。
     *
     * @return 客户端或 null
     */
    private RerankClient modelClient() {
        if (modelClientFactory == null) {
            return null;
        }
        try {
            return modelClientFactory.currentRerank();
        } catch (RuntimeException e) {
            log.warn("【P4-08】模型层重排不可用，回退 kb.rag.rerank.* | 原因={}", e.getMessage());
            return null;
        }
    }

    private void recordModelOutcome(RerankClient directClient, String outcome, long costMs) {
        if (modelMetrics == null || directClient == null) {
            return;
        }
        try {
            modelMetrics.recordModelRerank(directClient.providerName(), directClient.modelName(),
                    outcome, costMs);
            modelMetrics.recordModelHealth(directClient.providerName(), directClient.modelName(),
                    "success".equals(outcome) ? 1 : 0);
        } catch (RuntimeException ignored) {
            // 埋点失败不影响重排
        }
    }

    /**
     * 复制分片并写入模型分（其余字段原样保留）。
     *
     * @param origin 原始分片
     * @param score  模型分
     * @return 新分片
     */
    private RagChunk withScore(RagChunk origin, double score) {
        return RagChunk.builder()
                .chunkId(origin.getChunkId()).chunkIndex(origin.getChunkIndex())
                .docId(origin.getDocId()).docName(origin.getDocName())
                .kbId(origin.getKbId()).kbName(origin.getKbName())
                .content(origin.getContent()).charStart(origin.getCharStart())
                .charEnd(origin.getCharEnd()).vectorScore(origin.getVectorScore())
                .keywordScore(origin.getKeywordScore()).score(score)
                .build();
    }
}
