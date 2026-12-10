package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.MilvusProperties;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.CollectionSchema;
import io.milvus.grpc.DescribeCollectionResponse;
import io.milvus.grpc.FieldSchema;
import io.milvus.grpc.KeyValuePair;
import io.milvus.param.R;
import io.milvus.param.collection.DescribeCollectionParam;
import io.milvus.param.collection.HasCollectionParam;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 【P5-01】模型维度 × 集合维度探测单测。
 *
 * <p>守的是"运维能不能看懂"：错配时必须给出<b>两个可核对的数字</b>与一句能照做的建议；
 * Milvus 不可达时必须<b>不抛异常、不误判</b>（否则启动/健康检查会被外部依赖拖死）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class ModelVectorDimensionProbeTest {

    private MilvusClientProvider clientProvider;

    private MilvusServiceClient client;

    private ModelIdentityProvider identityProvider;

    private MilvusProperties milvusProperties;

    private ModelVectorDimensionProbe probe;

    @BeforeEach
    void setUp() {
        clientProvider = mock(MilvusClientProvider.class);
        client = mock(MilvusServiceClient.class);
        identityProvider = mock(ModelIdentityProvider.class);
        milvusProperties = new MilvusProperties();
        milvusProperties.setCollectionName("kb_chunk");
        when(clientProvider.require()).thenReturn(client);
        when(identityProvider.dimension()).thenReturn(512);
        probe = new ModelVectorDimensionProbe(clientProvider, milvusProperties, identityProvider);
    }

    private R<Boolean> existsR(boolean exists) {
        @SuppressWarnings("unchecked")
        R<Boolean> response = mock(R.class);
        when(response.getStatus()).thenReturn(R.Status.Success.getCode());
        when(response.getData()).thenReturn(exists);
        return response;
    }

    private R<DescribeCollectionResponse> describeR(int collectionDimension) {
        FieldSchema vectorField = FieldSchema.newBuilder()
                .setName("vector")
                .addTypeParams(KeyValuePair.newBuilder().setKey("dim").setValue(String.valueOf(collectionDimension)))
                .build();
        FieldSchema idField = FieldSchema.newBuilder().setName("chunk_id").build();
        DescribeCollectionResponse data = DescribeCollectionResponse.newBuilder()
                .setSchema(CollectionSchema.newBuilder().addFields(idField).addFields(vectorField))
                .build();
        @SuppressWarnings("unchecked")
        R<DescribeCollectionResponse> response = mock(R.class);
        when(response.getStatus()).thenReturn(R.Status.Success.getCode());
        when(response.getData()).thenReturn(data);
        return response;
    }

    private void stubCollection(boolean exists, int collectionDimension) {
        // 先造好替身再 stubbing：在 when(...) 的参数位置里再调用 when(...) 会触发
        // Mockito 的 UnfinishedStubbing（嵌套 stubbing）
        R<Boolean> existsResponse = existsR(exists);
        R<DescribeCollectionResponse> describeResponse = describeR(collectionDimension);
        when(client.hasCollection(any(HasCollectionParam.class))).thenReturn(existsResponse);
        when(client.describeCollection(any(DescribeCollectionParam.class))).thenReturn(describeResponse);
    }

    @Test
    @DisplayName("TC-DP01 模型 512 维 vs 集合 1024 维：报错必须带两个数字与处置建议")
    void mismatchGivesActionableMessage() {
        stubCollection(true, 1024);

        ModelVectorDimensionProbe.Check check = probe.refresh("test");

        assertThat(check.checked()).isTrue();
        assertThat(check.matched()).isFalse();
        assertThat(check.modelDimension()).isEqualTo(512);
        assertThat(check.collectionDimension()).isEqualTo(1024);
        assertThat(check.degraded()).as("错配只降级不 DOWN（BM25 仍可出结果）").isTrue();
        assertThat(check.message())
                .contains("当前模型维度=512")
                .contains("集合维度=1024")
                .contains("请切换模型或重建集合并重新向量化");
    }

    @Test
    @DisplayName("TC-DP02 维度一致：matched=true 且不降级")
    void matchedIsNotDegraded() {
        stubCollection(true, 512);

        ModelVectorDimensionProbe.Check check = probe.refresh("test");

        assertThat(check.checked()).isTrue();
        assertThat(check.matched()).isTrue();
        assertThat(check.degraded()).isFalse();
        assertThat(check.message()).contains("一致");
    }

    @Test
    @DisplayName("TC-DP03 集合尚未创建：视为一致并说明首建会按模型维度创建")
    void missingCollectionIsTreatedAsConsistent() {
        stubCollection(false, 1024);

        ModelVectorDimensionProbe.Check check = probe.refresh("test");

        assertThat(check.checked()).isTrue();
        assertThat(check.matched()).isTrue();
        assertThat(check.degraded()).isFalse();
        assertThat(check.message()).contains("尚未创建").contains("512");
    }

    @Test
    @DisplayName("TC-DP04 Milvus 不可达：checked=false、DEGRADED，但绝不抛异常")
    void unreachableMilvusDoesNotThrow() {
        when(clientProvider.require()).thenThrow(
                new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE, "Milvus 不可用：连接超时"));

        ModelVectorDimensionProbe.Check check = probe.refresh("test");

        assertThat(check.checked()).as("探测没做成时不能给出一致/不一致的结论").isFalse();
        assertThat(check.degraded()).isTrue();
        assertThat(check.message()).contains("维度探测暂不可用")
                .as("异常原文要透出来，运维才知道是依赖不可用")
                .contains("依赖服务不可用");
    }

    @Test
    @DisplayName("TC-DP05 hasCollection 返回错误码：同样只记不可用，不误判为一致")
    void hasCollectionErrorIsUnavailable() {
        @SuppressWarnings("unchecked")
        R<Boolean> failed = mock(R.class);
        when(failed.getStatus()).thenReturn(1);
        when(failed.getMessage()).thenReturn("collection not loaded");
        when(client.hasCollection(any(HasCollectionParam.class))).thenReturn(failed);

        ModelVectorDimensionProbe.Check check = probe.refresh("test");

        assertThat(check.checked()).isFalse();
        assertThat(check.degraded()).isTrue();
        assertThat(check.message()).contains("判断集合是否存在失败");
    }

    @Test
    @DisplayName("TC-DP06 集合存在但读不到向量字段维度：跳过判定而不是报不一致（避免假警）")
    void unreadableSchemaSkipsVerdict() {
        stubCollection(true, 1024);
        @SuppressWarnings("unchecked")
        R<DescribeCollectionResponse> failed = mock(R.class);
        when(failed.getStatus()).thenReturn(1);
        when(client.describeCollection(any(DescribeCollectionParam.class))).thenReturn(failed);

        ModelVectorDimensionProbe.Check check = probe.refresh("test");

        assertThat(check.checked()).isFalse();
        assertThat(check.degraded()).as("读不到 schema 不应触发降级").isFalse();
        assertThat(check.message()).contains("读不到向量字段维度");
    }

    @Test
    @DisplayName("TC-DP07 无法确定模型维度（<=0）时直接跳过，不去打扰 Milvus")
    void unknownModelDimensionSkips() {
        when(identityProvider.dimension()).thenReturn(0);

        ModelVectorDimensionProbe.Check check = probe.refresh("test");

        assertThat(check.checked()).isFalse();
        assertThat(check.message()).contains("无法确定生效模型维度");
    }

    @Test
    @DisplayName("TC-DP08 toMap 输出字段齐全（健康端点/排障端点都读它）")
    void toMapExposesAllFields() {
        stubCollection(true, 1024);

        assertThat(probe.refresh("test").toMap())
                .containsKeys("checked", "matched", "modelDimension", "collectionDimension",
                        "collection", "degraded", "message", "checkedAt");
    }
}
