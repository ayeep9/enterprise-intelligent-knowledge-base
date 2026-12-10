package com.enterprise.kb.rag.vector;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.model.ModelIdentityProvider;
import com.enterprise.kb.rag.model.RagModelProperties;
import com.enterprise.kb.vector.service.VectorizationWorker;
import com.enterprise.kb.vector.store.MilvusVectorStore;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import io.micrometer.tracing.Tracer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 【P5-02】向量集合受控重建服务。
 *
 * <p><b>为什么需要它</b>：P5-01 的维度探测能提前发现"模型维度 ≠ 集合维度"，
 * 但修复手段仍是手工删集合 + 手工重向量化——删完忘记重建索引、或重建后忘了把
 * 切片标记为待向量化，都会让检索静默失效。</p>
 *
 * <p><b>安全边界（三道闸，缺一不执行）</b>：</p>
 * <ol>
 *   <li>开关门控：{@code app.rag.model.collection-rebuild.enabled} 默认 false；</li>
 *   <li>人工确认：入参必须 {@code confirm=true}，防误触；</li>
 *   <li>维度一致：目标维度必须等于当前生效模型维度，避免"重建完还是错配"。</li>
 * </ol>
 *
 * <p><b>失败不静默丢数据</b>：删除前先记录集合快照（集合名 / 是否存在 / 旧维度），
 * 重建失败时按旧维度回建一次，并把回滚结果写进异常文案与日志。</p>
 *
 * <p><b>为什么只标记 + 异步重向量化</b>：全量重向量化可能持续数分钟，
 * 同步执行会让 HTTP 请求超时；这里把切片置为待处理并交给既有
 * {@link VectorizationWorker}，调用方拿 jobId 后查审计/指标观察进度。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class VectorCollectionRebuildService {

    /** 日志前缀 */
    private static final String LOG_TAG = "【P5-02 VECTOR-REBUILD】";

    /** 单库单次重向量化上限（与既有后台任务口径一致，避免单任务过大） */
    private static final int REBUILD_BATCH_LIMIT = 2000;

    private final MilvusVectorStore vectorStore;

    private final ModelIdentityProvider modelIdentityProvider;

    private final RagModelProperties modelProperties;

    private final KbChunkMapper chunkMapper;

    private final VectorizationWorker vectorizationWorker;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    @Autowired(required = false)
    private Tracer tracer;

    /**
     * 【P5-03】任务账本：未装配时（裁剪部署）重建照旧，只是不落库、不续跑。
     */
    @Autowired(required = false)
    private VectorRebuildJobService jobService;

    public VectorCollectionRebuildService(MilvusVectorStore vectorStore,
                                          ModelIdentityProvider modelIdentityProvider,
                                          RagModelProperties modelProperties,
                                          KbChunkMapper chunkMapper,
                                          VectorizationWorker vectorizationWorker) {
        this.vectorStore = vectorStore;
        this.modelIdentityProvider = modelIdentityProvider;
        this.modelProperties = modelProperties;
        this.chunkMapper = chunkMapper;
        this.vectorizationWorker = vectorizationWorker;
    }

    /**
     * 执行受控重建。
     *
     * @param targetDimension 目标维度（为空取当前模型维度）
     * @param confirm         是否确认（必须 true）
     * @return 重建结果（jobId / 集合 / 旧维度 / 新维度 / 待重向量化切片数）
     */
    public Map<String, Object> rebuild(Integer targetDimension, Boolean confirm) {
        return rebuild(targetDimension, confirm, null);
    }

    /**
     * 执行受控重建（带触发人，用于任务账本追溯）。
     *
     * @param targetDimension 目标维度（为空取当前模型维度）
     * @param confirm         是否确认（必须 true）
     * @param triggerUser     触发人（可空）
     * @return 重建结果
     */
    public Map<String, Object> rebuild(Integer targetDimension, Boolean confirm, String triggerUser) {
        assertEnabled();
        assertConfirmed(confirm);

        int modelDimension = modelIdentityProvider.dimension();
        int target = targetDimension == null ? modelDimension : targetDimension;
        if (target <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "目标维度必须大于 0：" + target);
        }
        if (target != modelDimension) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "目标维度 " + target + " 与当前模型维度 " + modelDimension
                            + " 不一致；请先切换到目标维度的模型，再重建集合");
        }

        MilvusVectorStore.CollectionSnapshot before = vectorStore.collectionSnapshot();
        String jobId = "rebuild-" + Instant.now().toEpochMilli() + "-" + UUID.randomUUID().toString().substring(0, 8);
        // 库列表与切片总数都在 kb_chunk 上取，与集合是否存在无关，所以先算再删集合：
        // 这样即便重建中途失败，任务账本里也有完整的"本来要处理哪些库、多少切片"。
        List<Long> kbIds = distinctKbIds();
        int chunkTotal = jobService == null ? 0 : jobService.countTotalChunks(kbIds);
        if (jobService != null) {
            jobService.create(jobId, target, kbIds, chunkTotal, triggerUser);
        }
        log.warn("{}开始重建集合 | jobId={} | 集合={} | 旧维度={} | 新维度={} | 旧集合存在={} | 知识库={} | 切片={}",
                LOG_TAG, jobId, before.collection(), before.dimension(), target, before.exists(),
                kbIds.size(), chunkTotal);
        tagSpan("rebuild:" + jobId);

        try {
            vectorStore.recreateCollection(target);
        } catch (RuntimeException ex) {
            boolean rolledBack = rollback(before);
            recordMetric("fail");
            if (jobService != null) {
                if (rolledBack) {
                    jobService.markRollback(jobId, "重建失败并已按旧维度回滚：" + ex);
                } else {
                    jobService.markFailed(jobId, "重建失败且回滚未成功：" + ex);
                }
            }
            log.error("{}重建失败 | jobId={} | 旧维度={} | 目标维度={} | 已回滚={} | 原因={}",
                    LOG_TAG, jobId, before.dimension(), target, rolledBack, ex.toString());
            throw new BizException(ErrorCode.SYSTEM_ERROR,
                    "集合重建失败：" + ex.getMessage() + "；已回滚=" + rolledBack
                            + "（旧维度=" + before.dimension() + "）");
        }

        // 先取库列表再按库标记：UPDATE 必须带 WHERE，否则被 BlockAttackInnerInterceptor 拦掉
        // （实测报 "Prohibition of table update operation"，整表更新属于被禁止的攻击面）。
        int marked = markChunksPending(kbIds);
        int triggered = triggerRevectorization(kbIds);
        if (jobService != null) {
            jobService.markRunning(jobId);
        }

        recordMetric("success");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jobId", jobId);
        result.put("collection", before.collection());
        result.put("previousDimension", before.dimension());
        result.put("targetDimension", target);
        result.put("previousCollectionExisted", before.exists());
        result.put("markedChunks", marked);
        result.put("chunkTotal", chunkTotal);
        result.put("knowledgeBases", kbIds.size());
        result.put("triggeredJobs", triggered);
        result.put("note", "切片已标记为待向量化并异步提交；进度查 "
                + "GET /api/rag/vector/rebuild-job/" + jobId
                + "（服务重启会自动续跑 RUNNING 任务），期间向量路可能不全、BM25 仍可用");
        log.info("{}重建完成 | jobId={} | 集合={} | 旧维度={} | 新维度={} | 标记切片={} | 知识库={} | 提交任务={}",
                LOG_TAG, jobId, before.collection(), before.dimension(), target,
                marked, kbIds.size(), triggered);
        return result;
    }

    /**
     * 只读：查看当前集合与模型维度（运维先看清再决定是否重建）。
     *
     * @return 维度对照
     */
    public Map<String, Object> dimensionView() {
        MilvusVectorStore.CollectionSnapshot snapshot = vectorStore.collectionSnapshot();
        int modelDimension = modelIdentityProvider.dimension();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("collection", snapshot.collection());
        data.put("collectionExists", snapshot.exists());
        data.put("collectionDimension", snapshot.dimension());
        data.put("modelDimension", modelDimension);
        data.put("matched", snapshot.exists() && snapshot.dimension() == modelDimension);
        data.put("enabled", modelProperties.collectionRebuildEnabled());
        data.put("provider", modelIdentityProvider.current().embeddingDescriptor());
        return data;
    }

    /** 开关闸。 */
    private void assertEnabled() {
        if (!modelProperties.collectionRebuildEnabled()) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "集合重建能力未开启：请先设置 app.rag.model.collection-rebuild.enabled=true");
        }
    }

    /** 确认闸。 */
    private void assertConfirmed(Boolean confirm) {
        if (!Boolean.TRUE.equals(confirm)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "重建会删除现有集合，必须在入参中显式确认 confirm=true");
        }
    }

    /**
     * 按旧维度回建集合。
     *
     * @param before 旧快照
     * @return true 表示回滚成功
     */
    private boolean rollback(MilvusVectorStore.CollectionSnapshot before) {
        if (!before.exists() || before.dimension() <= 0) {
            return false;
        }
        try {
            vectorStore.recreateCollection(before.dimension());
            log.warn("{}已按旧维度回建集合 | 集合={} | 维度={}", LOG_TAG, before.collection(), before.dimension());
            return true;
        } catch (RuntimeException rollbackError) {
            log.error("{}回滚失败 | 集合={} | 旧维度={} | 原因={}",
                    LOG_TAG, before.collection(), before.dimension(), rollbackError.toString());
            return false;
        }
    }

    /**
     * 把所有切片标记为待向量化。
     *
     * @return 受影响行数
     */
    private int markChunksPending(List<Long> kbIds) {
        int total = 0;
        for (Long kbId : kbIds) {
            if (kbId == null) {
                continue;
            }
            try {
                // 用列名字符串而不是 lambda：LambdaUpdateWrapper 依赖 MyBatis-Plus 的 lambda 缓存，
                // 纯单测（没有启动 MyBatis）会直接抛 "can not find lambda cache"。
                // 必须带 WHERE（eq kb_id）：BlockAttackInnerInterceptor 会拦"整表更新"，
                // 即使带了 ne 条件也可能被判定为攻击面（实测如此），改为按库逐个更新。
                total += chunkMapper.update(null, new UpdateWrapper<KbChunk>()
                        .set("vector_status", KbChunk.VECTOR_STATUS_PENDING)
                        .eq("kb_id", kbId));
            } catch (RuntimeException ex) {
                log.warn("{}标记待向量化失败（集合已重建，需要人工触发重向量化）| kbId={} | 原因={}",
                        LOG_TAG, kbId, ex.toString());
            }
        }
        return total;
    }

    /**
     * 取出有切片的库 ID 列表。
     *
     * @return 库 ID 列表
     */
    private List<Long> distinctKbIds() {
        try {
            List<Object> rows = chunkMapper.selectObjs(new QueryWrapper<KbChunk>()
                    .select("kb_id")
                    .groupBy("kb_id"));
            List<Long> kbIds = new ArrayList<>(rows.size());
            for (Object row : rows) {
                if (row instanceof Number number) {
                    kbIds.add(number.longValue());
                }
            }
            return kbIds;
        } catch (RuntimeException ex) {
            log.warn("{}读取知识库列表失败，跳过自动重向量化 | 原因={}", LOG_TAG, ex.toString());
            return List.of();
        }
    }

    /**
     * 逐库提交异步重向量化。
     *
     * @param kbIds 库 ID 列表
     * @return 成功提交的任务数
     */
    private int triggerRevectorization(List<Long> kbIds) {
        int triggered = 0;
        for (Long kbId : kbIds) {
            try {
                vectorizationWorker.vectorizeKnowledgeBaseAsync(kbId, REBUILD_BATCH_LIMIT);
                triggered++;
            } catch (RuntimeException ex) {
                log.warn("{}提交重向量化失败 | kbId={} | 原因={}", LOG_TAG, kbId, ex.toString());
            }
        }
        return triggered;
    }

    /** 打点（埋点异常不影响主流程）。 */
    private void recordMetric(String outcome) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordVectorRebuild(outcome);
        } catch (RuntimeException ex) {
            log.warn("{}重建指标打点失败 | 原因={}", LOG_TAG, ex.toString());
        }
    }

    /** 给当前 span 打阶段标记（不碰 span-tag 白名单）。 */
    private void tagSpan(String stage) {
        if (tracer == null) {
            return;
        }
        try {
            io.micrometer.tracing.Span span = tracer.currentSpan();
            if (span != null) {
                span.tag("vector-rebuild", stage);
            }
        } catch (RuntimeException ignored) {
            // 打标失败不影响重建
        }
    }
}
