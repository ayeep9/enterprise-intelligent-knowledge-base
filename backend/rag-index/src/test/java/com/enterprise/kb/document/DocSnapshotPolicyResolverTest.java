package com.enterprise.kb.document;

import com.enterprise.kb.document.config.DocSnapshotCleanProperties;
import com.enterprise.kb.document.dto.DocSnapshotPolicy;
import com.enterprise.kb.document.service.DocSnapshotPolicyResolver;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P2-23】快照策略解析单元测试（优先级矩阵）。
 *
 * <p>规则：<b>知识库独立配置 &gt; 全局 yml 配置</b>；知识库关闭开关时 {@code enabled=false}；
 * 知识库不存在时回落全局。这个矩阵是"生成"与"清理"两条链路共用的判断，必须钉死。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-23：文档快照策略解析")
@org.junit.jupiter.api.Tag("unit")
class DocSnapshotPolicyResolverTest {

    private static final long KB_ID = 7L;

    private final KnowledgeBaseMapper knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);

    private final DocSnapshotCleanProperties properties = globalProperties();

    private final DocSnapshotPolicyResolver resolver =
            new DocSnapshotPolicyResolver(knowledgeBaseMapper, properties);

    /**
     * 全局配置：保留 90 天、单文档上限 10。
     *
     * @return 配置
     */
    private static DocSnapshotCleanProperties globalProperties() {
        DocSnapshotCleanProperties props = new DocSnapshotCleanProperties();
        props.setRetainDays(90);
        props.setMaxCountPerDoc(10);
        return props;
    }

    /**
     * 构造知识库。
     *
     * @param enabled    快照开关（null 表示未设置）
     * @param maxCount   单文档上限（null 表示继承全局）
     * @param retainDays 保留天数（null 表示继承全局）
     * @return 知识库
     */
    private KnowledgeBase kb(Integer enabled, Integer maxCount, Integer retainDays) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(KB_ID);
        kb.setSnapshotEnabled(enabled);
        kb.setSnapshotMaxCount(maxCount);
        kb.setSnapshotRetainDays(retainDays);
        return kb;
    }

    @Test
    @DisplayName("TC-P1：知识库未配置 → 全部回落全局，来源标记 GLOBAL")
    void shouldFallbackToGlobalWhenKbNotConfigured() {
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(1, null, null));

        DocSnapshotPolicy policy = resolver.resolve(KB_ID);

        assertThat(policy.enabled()).isTrue();
        assertThat(policy.maxCountPerDoc()).isEqualTo(10);
        assertThat(policy.retainDays()).isEqualTo(90);
        assertThat(policy.kbCustomized()).isFalse();
        assertThat(policy.source()).isEqualTo(DocSnapshotPolicy.SOURCE_GLOBAL);
    }

    @Test
    @DisplayName("TC-P1：知识库独立配置覆盖全局（上限与天数都自定义）")
    void shouldOverrideGlobalWithKbConfig() {
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(1, 3, 7));

        DocSnapshotPolicy policy = resolver.resolve(KB_ID);

        assertThat(policy.maxCountPerDoc()).isEqualTo(3);
        assertThat(policy.retainDays()).isEqualTo(7);
        assertThat(policy.kbCustomized()).isTrue();
        assertThat(policy.source()).isEqualTo(DocSnapshotPolicy.SOURCE_KB);
    }

    @Test
    @DisplayName("TC-P1：只自定义其中一项时，另一项仍回落全局")
    void shouldMixKbAndGlobal() {
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(1, 20, null));
        DocSnapshotPolicy onlyMax = resolver.resolve(KB_ID);
        assertThat(onlyMax.maxCountPerDoc()).isEqualTo(20);
        assertThat(onlyMax.retainDays()).isEqualTo(90);

        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(1, null, 30));
        DocSnapshotPolicy onlyRetain = resolver.resolve(KB_ID);
        assertThat(onlyRetain.maxCountPerDoc()).isEqualTo(10);
        assertThat(onlyRetain.retainDays()).isEqualTo(30);
    }

    @Test
    @DisplayName("TC-P2：知识库关闭快照 → enabled=false（上限/天数仍解析出来，便于展示）")
    void shouldDisableWhenKbSwitchOff() {
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(0, 5, 30));

        DocSnapshotPolicy policy = resolver.resolve(KB_ID);

        assertThat(policy.enabled()).isFalse();
        assertThat(policy.maxCountPerDoc()).isEqualTo(5);
        assertThat(policy.retainDays()).isEqualTo(30);
    }

    @Test
    @DisplayName("TC-P2：知识库不存在 / kbId 为空 → 回落全局且默认开启（不让历史数据成孤儿）")
    void shouldFallbackWhenKbMissing() {
        when(knowledgeBaseMapper.selectById(999L)).thenReturn(null);

        DocSnapshotPolicy missing = resolver.resolve(999L);
        assertThat(missing.enabled()).isTrue();
        assertThat(missing.maxCountPerDoc()).isEqualTo(10);
        assertThat(missing.source()).isEqualTo(DocSnapshotPolicy.SOURCE_GLOBAL);

        assertThat(resolver.resolve(null).enabled()).isTrue();
    }

    @Test
    @DisplayName("TC-P2：知识库配置为非法值（0/负数）时按未配置处理，回落全局")
    void shouldIgnoreNonPositiveKbValues() {
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(1, 0, -1));

        DocSnapshotPolicy policy = resolver.resolve(KB_ID);

        assertThat(policy.maxCountPerDoc()).isEqualTo(10);
        assertThat(policy.retainDays()).isEqualTo(90);
        assertThat(policy.kbCustomized()).isFalse();
    }

    @Test
    @DisplayName("TC-P2：策略标识含来源/开关/上限/天数，供审计直接落库")
    void shouldDescribePolicyForAudit() {
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(kb(0, 3, 7));

        String describe = resolver.resolve(KB_ID).describe();

        assertThat(describe).contains("source=KB").contains("enabled=false")
                .contains("maxCountPerDoc=3").contains("retainDays=7");
    }
}
