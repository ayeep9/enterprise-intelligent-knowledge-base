package com.enterprise.kb.rag.model;

import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.MilvusProperties;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.DescribeCollectionResponse;
import io.milvus.grpc.FieldSchema;
import io.milvus.grpc.KeyValuePair;
import io.milvus.param.R;
import io.milvus.param.collection.DescribeCollectionParam;
import io.milvus.param.collection.HasCollectionParam;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 【P5-01】模型维度 × Milvus 集合维度的一致性探测。
 *
 * <p><b>为什么要在启动期探</b>：P4-08 接上 onnx 之后，"512 维模型写进 1024 维集合"这类错配
 * 只在<b>用户查询时</b>才炸，报的是 Milvus 的
 * {@code vector dimension mismatch, expected 4096, actual 2048}——数字是字节数，
 * 跟配置里的 1024/512 对不上，第一眼根本看不出是维度问题。提前探一次，把它变成
 * 一条能直接照着做的 WARN。</p>
 *
 * <p><b>为什么只记 DEGRADED 不阻断</b>：维度错配时向量路不可用，但 BM25 关键词路仍然能出结果
 * （P3-16 的融合链路本身允许单路失败）。直接 DOWN 会让编排层以为整条检索挂了。</p>
 *
 * <p><b>维度来源唯一</b>：与缓存指纹共用 {@link ModelIdentityProvider#dimension()}，
 * 避免"指纹按 512 算、探测按 1024 比"的漂移。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class ModelVectorDimensionProbe {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P5-01 DIMENSION】";

    /** 维度不匹配指标（Gauge，0=一致 / 1=不匹配） */
    public static final String METRIC_DIMENSION_MISMATCH = "app.rag.model.dimension_mismatch";

    /** 向量字段名（与 MilvusVectorStore 保持一致） */
    private static final String FIELD_VECTOR = "vector";

    private final MilvusClientProvider clientProvider;

    private final MilvusProperties milvusProperties;

    private final ModelIdentityProvider identityProvider;

    /** Gauge 的强引用载体：Micrometer 对 Gauge 只持弱引用，裸 lambda 会被 GC 成 NaN */
    private final AtomicInteger mismatchFlag = new AtomicInteger(0);

    private final AtomicBoolean gaugeRegistered = new AtomicBoolean(false);

    /** 最近一次探测结果（volatile：读路径无锁） */
    private volatile Check lastCheck;

    @Autowired(required = false)
    public ModelVectorDimensionProbe(MilvusClientProvider clientProvider, MilvusProperties milvusProperties,
                                     ModelIdentityProvider identityProvider) {
        this.clientProvider = clientProvider;
        this.milvusProperties = milvusProperties;
        this.identityProvider = identityProvider;
    }

    /**
     * 探测结果。
     *
     * @param checked            是否真的探测成功（false 表示 Milvus 不可达等，不做判定）
     * @param matched            维度是否一致（{@code checked=false} 时无语义）
     * @param modelDimension     生效模型维度
     * @param collectionDimension 集合维度；-1 表示集合不存在或读不到
     * @param collection         集合名
     * @param degraded           是否应把健康判成 DEGRADED
     * @param message            面向运维的说明
     * @param checkedAt          探测时间
     */
    public record Check(boolean checked, boolean matched, int modelDimension, int collectionDimension,
                        String collection, boolean degraded, String message, Instant checkedAt) {

        /** 供健康项/端点输出 */
        public java.util.Map<String, Object> toMap() {
            java.util.Map<String, Object> view = new java.util.LinkedHashMap<>();
            view.put("checked", checked);
            view.put("matched", matched);
            view.put("modelDimension", modelDimension);
            view.put("collectionDimension", collectionDimension);
            view.put("collection", collection);
            view.put("degraded", degraded);
            view.put("message", message);
            view.put("checkedAt", checkedAt == null ? null : checkedAt.toString());
            return view;
        }
    }

    /** 注册 Gauge（幂等：@RefreshScope 重建也不会重复注册报错） */
    @PostConstruct
    void registerGauge() {
        if (gaugeRegistered.compareAndSet(false, true)) {
            try {
                MetricsRegistry.gauge(METRIC_DIMENSION_MISMATCH, mismatchFlag::get);
            } catch (RuntimeException e) {
                log.warn("{}维度不匹配指标注册失败 | 原因={}", LOG_TAG, e.toString());
            }
        }
    }

    /**
     * 启动就绪后探一次。
     *
     * <p>不用 {@code @PostConstruct} 直接探：那时候 Milvus 懒连接可能还没被任何业务触碰，
     * 探针会把"尚未连接"误判成"不可用"。</p>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            refresh("startup");
        } catch (RuntimeException e) {
            log.warn("{}启动期维度探测异常（不影响启动） | 原因={}", LOG_TAG, e.toString());
        }
    }

    /**
     * 重新探测并刷新指标/缓存结果。
     *
     * @param trigger 触发来源（startup / lazy / manual），只用于日志
     * @return 探测结果
     */
    public synchronized Check refresh(String trigger) {
        Check check = probe();
        lastCheck = check;
        mismatchFlag.set(check.checked() && !check.matched() ? 1 : 0);
        logLine(check, trigger);
        return check;
    }

    /**
     * 读最近结果；没有则懒探一次（首次检索、健康检查都会走到）。
     *
     * @return 探测结果
     */
    public Check check() {
        Check current = lastCheck;
        if (current != null) {
            return current;
        }
        return refresh("lazy");
    }

    /** 实际探测逻辑：任何异常都转成 {@code checked=false}，不向上抛 */
    private Check probe() {
        int modelDimension = 0;
        try {
            modelDimension = identityProvider == null ? 0 : identityProvider.dimension();
        } catch (RuntimeException e) {
            log.warn("{}读取模型维度失败 | 原因={}", LOG_TAG, e.toString());
        }
        String collection = milvusProperties == null ? null : milvusProperties.getCollectionName();
        if (collection == null || collection.isBlank()) {
            return new Check(false, true, modelDimension, -1, "-", false,
                    "未配置 Milvus 集合名，跳过维度探测", Instant.now());
        }
        if (modelDimension <= 0) {
            return new Check(false, true, modelDimension, -1, collection, false,
                    "无法确定生效模型维度，跳过维度探测", Instant.now());
        }
        try {
            MilvusServiceClient client = clientProvider == null ? null : clientProvider.require();
            if (client == null) {
                return unavailable(modelDimension, collection, "Milvus 客户端不可用");
            }
            R<Boolean> exists = client.hasCollection(
                    HasCollectionParam.newBuilder().withCollectionName(collection).build());
            // R.getStatus() 是错误码整数（0=成功），不是 R.Status 枚举 —— 直接比枚举会永远为 false
            if (exists.getStatus() == null || exists.getStatus() != 0) {
                return unavailable(modelDimension, collection, "判断集合是否存在失败：" + exists.getMessage());
            }
            if (!Boolean.TRUE.equals(exists.getData())) {
                // 集合还没建：首次向量化会按当前模型维度创建，天然一致
                return new Check(true, true, modelDimension, modelDimension, collection, false,
                        "集合尚未创建，首次向量化将按模型维度 " + modelDimension + " 创建", Instant.now());
            }
            int collectionDimension = readDimension(client, collection);
            if (collectionDimension <= 0) {
                return new Check(false, true, modelDimension, -1, collection, false,
                        "集合存在但读不到向量字段维度，跳过判定", Instant.now());
            }
            boolean matched = collectionDimension == modelDimension;
            String message = matched
                    ? "模型维度与集合维度一致：" + modelDimension
                    : "当前模型维度=" + modelDimension + "，集合维度=" + collectionDimension
                            + "；请切换模型或重建集合并重新向量化";
            return new Check(true, matched, modelDimension, collectionDimension, collection, !matched,
                    message, Instant.now());
        } catch (RuntimeException e) {
            return unavailable(modelDimension, collection, e.toString());
        }
    }

    /** 从集合 schema 里读向量字段的 dim */
    private int readDimension(MilvusServiceClient client, String collection) {
        R<DescribeCollectionResponse> response = client.describeCollection(
                DescribeCollectionParam.newBuilder().withCollectionName(collection).build());
        if (response.getStatus() == null || response.getStatus() != 0 || response.getData() == null) {
            return -1;
        }
        List<FieldSchema> fields = response.getData().getSchema().getFieldsList();
        for (FieldSchema field : fields) {
            if (!FIELD_VECTOR.equals(field.getName())) {
                continue;
            }
            // 维度写在字段的 type_params 里（key=dim），不是 params —— 2.5.x 的 gRPC 定义如此
            for (KeyValuePair pair : field.getTypeParamsList()) {
                if ("dim".equals(pair.getKey())) {
                    try {
                        return Integer.parseInt(pair.getValue().trim());
                    } catch (NumberFormatException ignored) {
                        return -1;
                    }
                }
            }
        }
        return -1;
    }

    /** Milvus 不可达：只记 DEGRADED，不做维度判定 */
    private Check unavailable(int modelDimension, String collection, String reason) {
        log.warn("{}维度探测暂不可用（不阻断业务） | 集合={} | 模型维度={} | 原因={}",
                LOG_TAG, collection, modelDimension, reason);
        return new Check(false, true, modelDimension, -1, collection, true,
                "维度探测暂不可用：" + reason, Instant.now());
    }

    /** 结果日志：一致 INFO、错配 WARN（这条 WARN 文案是运维唯一可照做的入口） */
    private void logLine(Check check, String trigger) {
        if (!check.checked()) {
            return;
        }
        if (check.matched()) {
            log.info("{}维度一致 | 触发={} | 集合={} | 模型维度={} | 集合维度={}",
                    LOG_TAG, trigger, check.collection(), check.modelDimension(), check.collectionDimension());
        } else {
            log.warn("{}维度不一致 | 触发={} | 集合={} | {}",
                    LOG_TAG, trigger, check.collection(), check.message());
        }
    }
}
