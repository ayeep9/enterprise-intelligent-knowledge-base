package com.enterprise.kb.rag;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.label.RagCaseLabel;
import com.enterprise.kb.rag.label.RagCaseLabelResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-12】失败案例自动标签规则单元测试（纯函数，无 Spring/DB 依赖）。
 *
 * <p>覆盖需求指定的 5 条规则与 3 个关键边界：</p>
 * <ol>
 *     <li><b>无召回</b>：候选数为 0 且结果为空；</li>
 *     <li><b>重排全过滤</b>：有候选但结果为空，且权限剔除为 0（排除"被权限拦掉"的重叠解释）；</li>
 *     <li><b>查询过长</b>：原始 query 长度超过落库上限（与是否截断无关，只看原始长度）；</li>
 *     <li><b>权限拦截</b>：只要权限兜底剔除过至少 1 条就命中，与结果是否为空无关；</li>
 *     <li><b>未知召回信息</b>（{@code -1}）：不产生召回类标签，避免给"信息不足"的记录打错标签。</li>
 * </ol>
 *
 * <p><b>为什么"结果非空时绝不能打 no_chunk_retrieved"</b>：缓存命中时 {@code candidateCount} 取自首次落库值，
 * 若某次真实返回了结果却因为候选数恰为 0 被标成"无召回"，看板会出现"成功但有失败标签"的自相矛盾案例。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-12：失败案例自动标签规则")
@org.junit.jupiter.api.Tag("unit")
class RagCaseLabelResolverTest {

    /** 与 RagQueryHistoryService.QUERY_MAX 一致 */
    private static final int QUERY_MAX = 999;

    @Test
    @DisplayName("TC-L1：候选数 0 且结果为空 → 只命中 no_chunk_retrieved")
    void shouldTagNoChunkRetrieved() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve("年假有几天", 0, 0, List.of(), QUERY_MAX);

        assertThat(labels).containsExactly(RagCaseLabel.NO_CHUNK_RETRIEVED);
    }

    @Test
    @DisplayName("TC-L2：候选数 0 但结果非空（缓存命中口径）→ 不打 no_chunk_retrieved")
    void shouldNotTagNoChunkWhenResultNotEmpty() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve("年假有几天", 0, 0, chunks(2), QUERY_MAX);

        assertThat(labels).isEmpty();
    }

    @Test
    @DisplayName("TC-L3：有候选但结果为空且无权限剔除 → 命中 rerank_all_filtered")
    void shouldTagRerankAllFiltered() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve("年假有几天", 8, 0, List.of(), QUERY_MAX);

        assertThat(labels).containsExactly(RagCaseLabel.RERANK_ALL_FILTERED);
    }

    @Test
    @DisplayName("TC-L4：有候选、结果为空、但权限剔除过 → 只命中 kb_permission_deny（不重复标重排全过滤）")
    void shouldPreferPermissionDenyWhenFiltered() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve("年假有几天", 8, 3, List.of(), QUERY_MAX);

        assertThat(labels).containsExactly(RagCaseLabel.KB_PERMISSION_DENY);
    }

    @Test
    @DisplayName("TC-L5：查询长度 1000 > 999 → 命中 query_too_long（与结果是否为空无关）")
    void shouldTagQueryTooLong() {
        String query = "制".repeat(QUERY_MAX + 1);

        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve(query, 3, 0, chunks(1), QUERY_MAX);

        assertThat(labels).containsExactly(RagCaseLabel.QUERY_TOO_LONG);
    }

    @Test
    @DisplayName("TC-L6：查询长度刚好 999 → 不命中 query_too_long（边界不越界一格）")
    void shouldNotTagQueryAtLimit() {
        String query = "制".repeat(QUERY_MAX);

        assertThat(RagCaseLabelResolver.resolve(query, 3, 0, chunks(1), QUERY_MAX)).isEmpty();
    }

    @Test
    @DisplayName("TC-L7：权限剔除 > 0 且正常有结果 → 仅 kb_permission_deny")
    void shouldTagPermissionDenyWithResult() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve("年假有几天", 5, 2, chunks(3), QUERY_MAX);

        assertThat(labels).containsExactly(RagCaseLabel.KB_PERMISSION_DENY);
    }

    @Test
    @DisplayName("TC-L8：多规则同时命中 → 返回顺序固定为枚举声明顺序（落库稳定，便于比对）")
    void shouldKeepEnumOrderWhenMultipleHit() {
        String query = "制".repeat(QUERY_MAX + 1);

        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve(query, 0, 4, List.of(), QUERY_MAX);

        assertThat(labels).containsExactly(
                RagCaseLabel.NO_CHUNK_RETRIEVED,
                RagCaseLabel.QUERY_TOO_LONG,
                RagCaseLabel.KB_PERMISSION_DENY);
    }

    @Test
    @DisplayName("TC-L9：召回信息未知（-1，P3-08 旧调用口径）→ 不打召回类标签")
    void shouldIgnoreUnknownCounts() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve("年假有几天", -1, -1, List.of(), QUERY_MAX);

        assertThat(labels).isEmpty();
    }

    @Test
    @DisplayName("TC-L10：正常召回且无异常 → 空标签列表（绝不返回 null）")
    void shouldReturnEmptyListForHealthyRetrieval() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve("年假有几天", 6, 0, chunks(4), QUERY_MAX);

        assertThat(labels).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("TC-L11：contexts 为 null 等价空结果；query 为 null 不触发 query_too_long")
    void shouldHandleNullInputs() {
        List<RagCaseLabel> labels = RagCaseLabelResolver.resolve(null, 0, 0, null, QUERY_MAX);

        assertThat(labels).containsExactly(RagCaseLabel.NO_CHUNK_RETRIEVED);
    }

    /**
     * 构造 count 个上下文分片（只用于"是否为空"判定，无需真实内容）。
     *
     * @param count 数量
     * @return 分片列表
     */
    private List<RagChunk> chunks(int count) {
        List<RagChunk> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(RagChunk.builder().chunkId((long) i).docId(1L).kbId(7L).score(0.8D).build());
        }
        return list;
    }
}
