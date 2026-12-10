package com.enterprise.kb.vector.store;

import com.enterprise.kb.vector.config.EmbeddingProperties;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import io.milvus.param.collection.FlushParam;
import io.milvus.param.dml.DeleteParam;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Milvus 向量库适配层测试 —— 直接对接真实 Milvus。
 *
 * <p><b>隔离方式</b>：每个用例使用自己独占的 {@code kb_id} 区间，
 * 因此不需要在每条用例前清空集合。这不是为了省事——早期版本用"每条用例全量删除"
 * 做隔离，实测整个测试类要跑 200 秒以上，其中绝大部分时间花在
 * "按表达式删除全部数据"上（Milvus 的按表达式删除内部要先查询出主键）。
 * 用 ID 区间隔离后，清理只需要在类结束时做一次。</p>
 *
 * <p>使用独立集合 {@code kb_chunk_test}，不污染开发数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = "kb.milvus.collection-name=kb_chunk_test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class MilvusVectorStoreTest {

    /** 本测试类独占的知识库ID区间下界 */
    private static final long KB_BASE = 9100L;

    @Autowired
    private VectorStore vectorStore;

    /**
     * 【P4-02】客户端改为懒初始化后，测试里也通过 provider 取，
     * 这样"Milvus 不可用"时得到的是明确的 50002 而不是注入失败。
     */
    @Autowired
    private com.enterprise.kb.vector.config.MilvusClientProvider milvusClientProvider;

    @Autowired
    private MilvusProperties milvusProperties;

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private EmbeddingProperties embeddingProperties;

    @BeforeAll
    void createCollection() {
        long startAt = System.currentTimeMillis();
        vectorStore.ensureCollection();
        System.out.println("[耗时] ensureCollection = " + (System.currentTimeMillis() - startAt) + "ms");
    }

    @AfterAll
    void tearDown() {
        // 不 flush：默认写入路径不 flush（会封 segment 并重建索引，代价约 10 秒），
        // 删除在 STRONG 一致性下立即可见，清理本身不需要 flush
        milvusClientProvider.require().delete(DeleteParam.newBuilder()
                .withCollectionName(milvusProperties.getCollectionName())
                .withExpr("kb_id >= " + KB_BASE)
                .build());
    }

    @Test
    @DisplayName("维度配置应与向量库集合的维度一致")
    void dimensionShouldBeConsistent() {
        assertThat(embeddingProperties.getDimension()).isEqualTo(embeddingClient.dimension());
        assertThat(vectorStore.count()).isGreaterThanOrEqualTo(0L);
    }

    @Test
    @DisplayName("写入后应能检索到，并按相似度降序返回")
    void shouldUpsertAndSearch() {
        long kbId = KB_BASE + 1;
        float[] target = embeddingClient.embed("差旅费报销标准与审批流程");
        float[] other = embeddingClient.embed("完全无关的天气话题内容");

        long t1 = System.currentTimeMillis();
        vectorStore.upsertChunks(List.of(
                new ChunkVector(1001L, kbId, 8001L, 0, target),
                new ChunkVector(1002L, kbId, 8001L, 1, other)));
        long upsertMs = System.currentTimeMillis() - t1;

        long t2 = System.currentTimeMillis();
        List<VectorMatch> matches = vectorStore.search(target, List.of(kbId), 10, 0.0);
        long searchMs = System.currentTimeMillis() - t2;
        System.out.printf("[耗时] upsert(2条)=%dms  search=%dms%n", upsertMs, searchMs);

        assertThat(matches).isNotEmpty();
        assertThat(matches.get(0).chunkId()).as("与查询向量相同的切片应排第一").isEqualTo(1001L);
        assertThat(matches.get(0).score()).isGreaterThan(0.99f);
    }

    @Test
    @DisplayName("kb_id 过滤应生效：只能检索到指定知识库的向量（权限下推的基础）")
    void shouldFilterByKnowledgeBase() {
        long kbA = KB_BASE + 2;
        long kbB = KB_BASE + 3;
        vectorStore.upsertChunks(List.of(
                new ChunkVector(2001L, kbA, 8001L, 0, embeddingClient.embed("私有知识库的内容")),
                new ChunkVector(2002L, kbB, 8002L, 0, embeddingClient.embed("公开知识库的内容"))));

        List<VectorMatch> onlyB = vectorStore.search(
                embeddingClient.embed("知识库的内容"), List.of(kbB), 10, 0.0);
        List<VectorMatch> both = vectorStore.search(
                embeddingClient.embed("知识库的内容"), List.of(kbA, kbB), 10, 0.0);

        assertThat(onlyB).extracting(VectorMatch::chunkId).containsExactly(2002L);
        assertThat(both).extracting(VectorMatch::chunkId).containsExactlyInAnyOrder(2001L, 2002L);
    }

    @Test
    @DisplayName("可见知识库为空时应直接返回空结果，不发起远程调用")
    void emptyScopeShouldReturnEmpty() {
        vectorStore.upsertChunks(List.of(
                new ChunkVector(3001L, KB_BASE + 4, 8001L, 0, embeddingClient.embed("任意内容"))));

        assertThat(vectorStore.search(embeddingClient.embed("任意内容"), List.of(), 10, 0.0)).isEmpty();
    }

    @Test
    @DisplayName("相似度下限应过滤掉低相关结果")
    void minScoreShouldFilterResults() {
        long kbId = KB_BASE + 5;
        vectorStore.upsertChunks(List.of(
                new ChunkVector(4001L, kbId, 8001L, 0, embeddingClient.embed("差旅费报销标准与审批流程")),
                new ChunkVector(4002L, kbId, 8001L, 1, embeddingClient.embed("今天天气很好适合散步"))));

        float[] query = embeddingClient.embed("差旅费报销标准与审批流程");
        List<VectorMatch> noFilter = vectorStore.search(query, List.of(kbId), 10, 0.0);
        List<VectorMatch> highThreshold = vectorStore.search(query, List.of(kbId), 10, 0.9);

        assertThat(noFilter).hasSize(2);
        assertThat(highThreshold).extracting(VectorMatch::chunkId).containsExactly(4001L);
    }

    @Test
    @DisplayName("同一主键重复写入应覆盖而不是产生重复记录（upsert 幂等）")
    void upsertShouldBeIdempotent() {
        long kbId = KB_BASE + 6;
        float[] first = embeddingClient.embed("第一版内容");
        float[] second = embeddingClient.embed("第二版内容");
        long chunkId = 5001L;

        vectorStore.upsertChunks(List.of(new ChunkVector(chunkId, kbId, 8001L, 0, first)));
        vectorStore.upsertChunks(List.of(new ChunkVector(chunkId, kbId, 8001L, 0, second)));

        List<VectorMatch> matches = vectorStore.search(second, List.of(kbId), 10, 0.0);

        assertThat(matches).hasSize(1);
        assertThat(matches.get(0).chunkId()).isEqualTo(chunkId);
        assertThat(matches.get(0).score()).isGreaterThan(0.99f);
    }

    @Test
    @DisplayName("按文档删除向量后应检索不到（重新解析与删除文档时的关键能力）")
    void shouldDeleteByDocument() {
        long kbId = KB_BASE + 7;
        vectorStore.upsertChunks(List.of(
                new ChunkVector(6001L, kbId, 8901L, 0, embeddingClient.embed("待删除文档的内容甲")),
                new ChunkVector(6002L, kbId, 8902L, 0, embeddingClient.embed("待删除文档的内容乙"))));

        long t1 = System.currentTimeMillis();
        vectorStore.deleteByDocument(8901L);
        System.out.println("[耗时] deleteByDocument = " + (System.currentTimeMillis() - t1) + "ms");

        List<VectorMatch> matches = vectorStore.search(
                embeddingClient.embed("待删除文档的内容甲"), List.of(kbId), 10, 0.0);
        assertThat(matches).extracting(VectorMatch::chunkId).doesNotContain(6001L);
    }

    @Test
    @DisplayName("按知识库删除向量应清空该库全部向量")
    void shouldDeleteByKnowledgeBase() {
        long kbA = KB_BASE + 8;
        long kbB = KB_BASE + 9;
        vectorStore.upsertChunks(List.of(
                new ChunkVector(7001L, kbA, 8101L, 0, embeddingClient.embed("知识库甲的向量")),
                new ChunkVector(7002L, kbB, 8102L, 0, embeddingClient.embed("知识库乙的向量"))));

        vectorStore.deleteByKnowledgeBase(kbA);

        List<VectorMatch> remaining = vectorStore.search(
                embeddingClient.embed("知识库甲的向量"), List.of(kbA, kbB), 10, 0.0);
        assertThat(remaining).extracting(VectorMatch::chunkId).containsExactly(7002L);
    }

    @Test
    @DisplayName("count 应反映集合中的实体数量")
    void countShouldReflectInsertedRows() throws Exception {
        long before = vectorStore.count();
        vectorStore.upsertChunks(List.of(
                new ChunkVector(8001L, KB_BASE + 10, 8001L, 0, embeddingClient.embed("计数验证甲")),
                new ChunkVector(8002L, KB_BASE + 10, 8001L, 1, embeddingClient.embed("计数验证乙")),
                new ChunkVector(8003L, KB_BASE + 10, 8001L, 2, embeddingClient.embed("计数验证丙"))));

        // row_count 统计依赖 flush 落地，而 flush 是异步的，因此轮询等待
        long observed = before;
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            observed = vectorStore.count();
            if (observed >= before + 3) {
                break;
            }
            Thread.sleep(500L);
        }

        assertThat(observed)
                .as("写入 3 条后集合实体数应从 %d 增长到至少 %d，实际 %d", before, before + 3, observed)
                .isGreaterThanOrEqualTo(before + 3);
    }
}
