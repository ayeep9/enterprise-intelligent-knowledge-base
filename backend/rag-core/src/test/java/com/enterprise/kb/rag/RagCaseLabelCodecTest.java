package com.enterprise.kb.rag;

import com.enterprise.kb.rag.label.RagCaseLabel;
import com.enterprise.kb.rag.label.RagCaseLabelCodec;
import com.enterprise.kb.rag.label.RagLabelFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-12】标签编解码 + 枚举 + 筛选条件单元测试（纯函数，无 Spring/DB 依赖）。
 *
 * <p>覆盖三类"数据安全"边界，都是线上最容易出事的点：</p>
 * <ol>
 *     <li><b>写</b>：没有任何标签时必须写 {@code null} 而不是 {@code {"case_labels":[]}}（省空间、且让"无标签"与"脏数据"可区分）；</li>
 *     <li><b>读</b>：脏数据（非 JSON、非对象、case_labels 不是数组、含已下线编码）一律降级为"少一个标签"，
 *         <b>绝不能让整条案例查询失败</b>；</li>
 *     <li><b>筛选</b>：只勾 user_dislike 时不应产生 JSON 条件（走反馈表），且 {@code isEmpty()} 必须为 false，
 *         否则 Mapper 会丢掉整个标签片段，导致"筛了等于没筛"却毫无报错。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-12：标签编解码与筛选条件")
@org.junit.jupiter.api.Tag("unit")
class RagCaseLabelCodecTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    // ==================================================================
    // 写：编码
    // ==================================================================

    @Test
    @DisplayName("TC-C1：无标签 → 写 null（不写空数组）")
    void shouldWriteNullWhenNoLabels() throws Exception {
        assertThat(RagCaseLabelCodec.toJson(objectMapper, List.of())).isNull();
        assertThat(RagCaseLabelCodec.toJson(objectMapper, null)).isNull();
    }

    @Test
    @DisplayName("TC-C2：多标签 → {\"case_labels\":[...]}，顺序与入参一致")
    void shouldWriteLabelsInOrder() throws Exception {
        String json = RagCaseLabelCodec.toJson(objectMapper,
                List.of(RagCaseLabel.NO_CHUNK_RETRIEVED, RagCaseLabel.QUERY_TOO_LONG));

        assertThat(json).isEqualTo("{\"case_labels\":[\"no_chunk_retrieved\",\"query_too_long\"]}");
    }

    // ==================================================================
    // 读：解码（含脏数据降级）
    // ==================================================================

    @Test
    @DisplayName("TC-C3：编解码往返一致")
    void shouldRoundTrip() throws Exception {
        String json = RagCaseLabelCodec.toJson(objectMapper,
                List.of(RagCaseLabel.KB_PERMISSION_DENY, RagCaseLabel.RERANK_ALL_FILTERED));

        assertThat(RagCaseLabelCodec.parse(objectMapper, json))
                .containsExactly(RagCaseLabel.KB_PERMISSION_DENY, RagCaseLabel.RERANK_ALL_FILTERED);
    }

    @Test
    @DisplayName("TC-C4：null / 空串 / 非法 JSON / 数组根 / 空对象 → 空列表且不抛异常")
    void shouldDegradeForDirtyJson() {
        assertThat(RagCaseLabelCodec.parse(objectMapper, null)).isEmpty();
        assertThat(RagCaseLabelCodec.parse(objectMapper, "  ")).isEmpty();
        assertThat(RagCaseLabelCodec.parse(objectMapper, "not-json")).isEmpty();
        assertThat(RagCaseLabelCodec.parse(objectMapper, "[]")).isEmpty();
        assertThat(RagCaseLabelCodec.parse(objectMapper, "{}")).isEmpty();
    }

    @Test
    @DisplayName("TC-C5：case_labels 不是数组（脏数据）→ 空列表，不抛异常")
    void shouldDegradeWhenLabelsNotArray() {
        assertThat(RagCaseLabelCodec.parse(objectMapper, "{\"case_labels\":\"no_chunk_retrieved\"}")).isEmpty();
        assertThat(RagCaseLabelCodec.parse(objectMapper, "{\"case_labels\":null}")).isEmpty();
        assertThat(RagCaseLabelCodec.parse(objectMapper, "{\"case_labels\":{\"a\":1}}")).isEmpty();
    }

    @Test
    @DisplayName("TC-C6：含已下线/未知编码 → 跳过未知、保留已知（历史数据可读）")
    void shouldSkipUnknownCodes() {
        assertThat(RagCaseLabelCodec.parse(objectMapper,
                "{\"case_labels\":[\"no_chunk_retrieved\",\"legacy_label\",\"user_dislike\"]}"))
                .containsExactly(RagCaseLabel.NO_CHUNK_RETRIEVED, RagCaseLabel.USER_DISLIKE);
    }

    // ==================================================================
    // 枚举
    // ==================================================================

    @Test
    @DisplayName("TC-C7：fromCode 去空格且大小写敏感；不认识返回 null；allCodes 固定 5 个")
    void shouldParseCodeStrictly() {
        assertThat(RagCaseLabel.fromCode(" user_dislike ")).isEqualTo(RagCaseLabel.USER_DISLIKE);
        assertThat(RagCaseLabel.fromCode("USER_DISLIKE")).isNull();
        assertThat(RagCaseLabel.fromCode(" ")).isNull();
        assertThat(RagCaseLabel.fromCode(null)).isNull();
        assertThat(RagCaseLabel.allCodes()).containsExactly(
                "no_chunk_retrieved", "rerank_all_filtered", "query_too_long",
                "kb_permission_deny", "user_dislike");
    }

    // ==================================================================
    // 筛选条件
    // ==================================================================

    @Test
    @DisplayName("TC-C8：空列表 → none()，isEmpty=true（Mapper 不输出标签片段）")
    void shouldProduceNoneForEmptyLabels() {
        assertThat(RagLabelFilter.of(List.of()).isEmpty()).isTrue();
        assertThat(RagLabelFilter.none().isEmpty()).isTrue();
        assertThat(RagLabelFilter.none().getLabelsJson()).isNull();
        assertThat(RagLabelFilter.none().isIncludeDislike()).isFalse();
    }

    @Test
    @DisplayName("TC-C9：只勾点踩 → 不产生 JSON 条件，但 includeDislike=true 且 isEmpty=false")
    void shouldUseFeedbackConditionForDislikeOnly() {
        RagLabelFilter filter = RagLabelFilter.of(List.of(RagCaseLabel.USER_DISLIKE));

        assertThat(filter.getLabelsJson()).isNull();
        assertThat(filter.isIncludeDislike()).isTrue();
        assertThat(filter.isEmpty()).as("只勾点踩仍必须输出条件").isFalse();
    }

    @Test
    @DisplayName("TC-C10：混合勾选 → JSON 数组只含落库标签，点踩走独立条件")
    void shouldSplitStoredLabelsAndDislike() {
        RagLabelFilter filter = RagLabelFilter.of(
                List.of(RagCaseLabel.QUERY_TOO_LONG, RagCaseLabel.USER_DISLIKE, RagCaseLabel.NO_CHUNK_RETRIEVED));

        assertThat(filter.getLabelsJson()).isEqualTo("[\"query_too_long\",\"no_chunk_retrieved\"]");
        assertThat(filter.isIncludeDislike()).isTrue();
        assertThat(filter.isEmpty()).isFalse();
    }

    @Test
    @DisplayName("TC-C11：重复勾选同一标签 → JSON 内不重复")
    void shouldDeduplicateCodes() {
        RagLabelFilter filter = RagLabelFilter.of(
                List.of(RagCaseLabel.NO_CHUNK_RETRIEVED, RagCaseLabel.NO_CHUNK_RETRIEVED));

        assertThat(filter.getLabelsJson()).isEqualTo("[\"no_chunk_retrieved\"]");
    }
}
