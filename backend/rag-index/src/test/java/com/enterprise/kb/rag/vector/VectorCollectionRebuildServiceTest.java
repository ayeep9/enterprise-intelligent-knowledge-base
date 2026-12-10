package com.enterprise.kb.rag.vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.rag.model.ModelIdentityProvider;
import com.enterprise.kb.rag.model.RagModelProperties;
import com.enterprise.kb.vector.service.VectorizationWorker;
import com.enterprise.kb.vector.store.MilvusVectorStore;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 【P5-02】向量集合受控重建单测。
 *
 * <p>三个门（开关 / 确认 / 维度一致）必须逐一有独立用例——它们的失败文案是运维唯一的
 * 线索，混在一条断言里就再也分不清是哪道闸拦下的。回滚路径单独一条：删完集合再建失败
 * 是最危险的中间态，必须证明"会按旧维度回建"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P5-02 向量集合受控重建")
class VectorCollectionRebuildServiceTest {

    private static final int MODEL_DIMENSION = 512;

    private MilvusVectorStore vectorStore;

    private ModelIdentityProvider identityProvider;

    private RagModelProperties modelProperties;

    private KbChunkMapper chunkMapper;

    private VectorizationWorker vectorizationWorker;

    private VectorCollectionRebuildService service;

    @BeforeEach
    void setUp() {
        vectorStore = mock(MilvusVectorStore.class);
        identityProvider = mock(ModelIdentityProvider.class);
        modelProperties = new RagModelProperties();
        chunkMapper = mock(KbChunkMapper.class);
        vectorizationWorker = mock(VectorizationWorker.class);

        when(identityProvider.dimension()).thenReturn(MODEL_DIMENSION);
        when(identityProvider.current()).thenReturn(new ModelIdentityProvider.Identity(
                "onnx-bge-m3", "bge-small-zh-v1.5.onnx", MODEL_DIMENSION, "none", "-"));
        when(vectorStore.collectionSnapshot()).thenReturn(
                new MilvusVectorStore.CollectionSnapshot("kb_chunk_onnx", true, MODEL_DIMENSION));

        service = new VectorCollectionRebuildService(vectorStore, identityProvider,
                modelProperties, chunkMapper, vectorizationWorker);
    }

    /**
     * 断言业务异常并检查 detail 文案。
     *
     * <p>为什么不用 {@code hasMessageContaining}：{@code BizException} 的 {@code getMessage()}
     * 固定是 ErrorCode 的通用文案（如"参数校验失败"），真正给运维看的细节在 {@code detail} 里，
     * 直接断言 message 会永远失败（P5-01 踩过同一个坑）。</p>
     *
     * @param action  被测动作
     * @param keyword detail 里必须出现的片段
     */
    private static void assertBizDetail(org.assertj.core.api.ThrowableAssert.ThrowingCallable action,
                                        String keyword) {
        assertThatThrownBy(action)
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains(keyword));
    }

    @Test
    @DisplayName("开关关闭：直接拒绝，不触碰 Milvus")
    void disabledBySwitch() {
        assertBizDetail(() -> service.rebuild(null, true), "collection-rebuild.enabled");

        verify(vectorStore, never()).recreateCollection(anyInt());
        verify(vectorStore, never()).collectionSnapshot();
    }

    @Test
    @DisplayName("未确认：拒绝，不触碰 Milvus")
    void requiresExplicitConfirm() {
        modelProperties.getCollectionRebuild().setEnabled(true);

        assertBizDetail(() -> service.rebuild(null, null), "confirm=true");
        assertBizDetail(() -> service.rebuild(null, Boolean.FALSE), "confirm=true");

        verify(vectorStore, never()).recreateCollection(anyInt());
    }

    @Test
    @DisplayName("目标维度与模型维度不一致：拒绝重建")
    void rejectsDimensionMismatch() {
        modelProperties.getCollectionRebuild().setEnabled(true);

        assertBizDetail(() -> service.rebuild(1024, true), "与当前模型维度 512 不一致");

        verify(vectorStore, never()).recreateCollection(anyInt());
    }

    @Test
    @DisplayName("成功路径：按模型维度重建 + 切片置待处理 + 逐库提交重向量化")
    void rebuildsAndTriggersRevectorization() {
        modelProperties.getCollectionRebuild().setEnabled(true);
        // 按库逐个更新（2 个库）：3 + 4 = 7，总量与"全部标记"语义一致
        when(chunkMapper.update(any(), any(Wrapper.class))).thenReturn(3, 4);
        when(chunkMapper.selectObjs(any(Wrapper.class))).thenReturn(List.of(2L, 3L));

        Map<String, Object> result = service.rebuild(null, true);

        verify(vectorStore).recreateCollection(eq(MODEL_DIMENSION));
        verify(vectorizationWorker).vectorizeKnowledgeBaseAsync(eq(2L), anyInt());
        verify(vectorizationWorker).vectorizeKnowledgeBaseAsync(eq(3L), anyInt());
        assertThat(result).containsEntry("collection", "kb_chunk_onnx")
                .containsEntry("previousDimension", MODEL_DIMENSION)
                .containsEntry("targetDimension", MODEL_DIMENSION)
                .containsEntry("markedChunks", 7)
                .containsEntry("knowledgeBases", 2)
                .containsEntry("triggeredJobs", 2);
        assertThat(result.get("jobId").toString()).startsWith("rebuild-");
        assertThat(result.get("note").toString()).contains("BM25");
    }

    @Test
    @DisplayName("重建失败：按旧维度回滚，异常文案写明回滚结果")
    void rollsBackToPreviousDimensionOnFailure() {
        modelProperties.getCollectionRebuild().setEnabled(true);
        when(vectorStore.collectionSnapshot()).thenReturn(
                new MilvusVectorStore.CollectionSnapshot("kb_chunk_onnx", true, 1024));
        org.mockito.Mockito.doThrow(new IllegalStateException("milvus timeout"))
                .doNothing()
                .when(vectorStore).recreateCollection(anyInt());

        assertBizDetail(() -> service.rebuild(null, true), "已回滚=true");

        // 第一次按目标维度、第二次按旧维度（1024）回建
        verify(vectorStore).recreateCollection(eq(MODEL_DIMENSION));
        verify(vectorStore).recreateCollection(eq(1024));
        verify(vectorizationWorker, never()).vectorizeKnowledgeBaseAsync(anyLong(), anyInt());
    }

    @Test
    @DisplayName("只读维度对照：集合与模型维度不一致时 matched=false，并暴露开关状态")
    void dimensionViewReportsMismatch() {
        when(vectorStore.collectionSnapshot()).thenReturn(
                new MilvusVectorStore.CollectionSnapshot("kb_chunk", true, 1024));

        Map<String, Object> view = service.dimensionView();

        assertThat(view).containsEntry("collection", "kb_chunk")
                .containsEntry("collectionDimension", 1024)
                .containsEntry("modelDimension", MODEL_DIMENSION)
                .containsEntry("matched", false)
                .containsEntry("enabled", false);
    }

    @Test
    @DisplayName("集合尚不存在时：快照维度为 0，重建直接建新集合（不回滚）")
    void rebuildWithoutExistingCollection() {
        modelProperties.getCollectionRebuild().setEnabled(true);
        when(vectorStore.collectionSnapshot()).thenReturn(
                new MilvusVectorStore.CollectionSnapshot("kb_chunk_onnx", false, 0));
        when(chunkMapper.update(any(), any(Wrapper.class))).thenReturn(0);
        when(chunkMapper.selectObjs(any(Wrapper.class))).thenReturn(List.<Object>of());

        Map<String, Object> result = service.rebuild(MODEL_DIMENSION, true);

        assertThat(result).containsEntry("previousCollectionExisted", false)
                .containsEntry("markedChunks", 0)
                .containsEntry("triggeredJobs", 0);
        verify(vectorStore).recreateCollection(eq(MODEL_DIMENSION));
    }
}
