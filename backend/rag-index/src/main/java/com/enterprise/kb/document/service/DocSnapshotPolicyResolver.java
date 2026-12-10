package com.enterprise.kb.document.service;

import com.enterprise.kb.document.config.DocSnapshotCleanProperties;
import com.enterprise.kb.document.dto.DocSnapshotPolicy;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 【P2-23】文档快照策略解析：<b>知识库独立配置 &gt; 全局 yml 配置</b>。
 *
 * <p><b>三条规则</b>：</p>
 * <ol>
 *     <li><b>开关</b>：知识库 {@code snapshot_enabled = 0} → 该库关闭快照；
 *         {@code 1} 或未设置（NULL/库不存在）→ 允许生成。关闭只看知识库，不受全局清理开关影响
 *         （全局 {@code kb.doc.snapshot.enabled} 管的是"清理任务要不要跑"，与"是否生成快照"是两件事）。</li>
 *     <li><b>数量上限</b>：知识库 {@code snapshot_max_count} 非空且 &gt; 0 时优先，否则回落全局
 *         {@code kb.doc.snapshot.max-count-per-doc}。</li>
 *     <li><b>保留天数</b>：知识库 {@code snapshot_retain_days} 非空且 &gt; 0 时优先，否则回落全局
 *         {@code kb.doc.snapshot.retain-days}。</li>
 * </ol>
 *
 * <p><b>为什么把解析单独抽出来</b>：生成（{@code DocSnapshotService}）与清理
 * （{@code DocSnapshotCleanService}）必须用<b>同一套</b>优先级规则，否则会出现
 * "生成时按知识库上限、清理时按全局上限"这类自相矛盾的行为。抽成一个组件后，
 * 两条链路共用一处判断，也便于单元测试直接覆盖优先级矩阵。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocSnapshotPolicyResolver {

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    private final DocSnapshotCleanProperties properties;

    /**
     * 解析指定知识库的生效快照策略。
     *
     * @param kbId 知识库ID（可为 null：文档没有归属知识库时按全局处理）
     * @return 生效策略（永不返回 null）
     */
    public DocSnapshotPolicy resolve(Long kbId) {
        KnowledgeBase kb = kbId == null ? null : knowledgeBaseMapper.selectById(kbId);
        if (kb == null) {
            // 知识库不存在（例如已被删除，快照仍在）：按全局兜底，避免历史数据成为"永远不会被清理的孤儿"
            return global();
        }
        boolean enabled = kb.getSnapshotEnabled() == null || kb.getSnapshotEnabled() == 1;
        boolean customized = false;
        int maxCount = properties.effectiveMaxCountPerDoc();
        if (kb.getSnapshotMaxCount() != null && kb.getSnapshotMaxCount() > 0) {
            maxCount = kb.getSnapshotMaxCount();
            customized = true;
        }
        int retainDays = properties.effectiveRetainDays();
        if (kb.getSnapshotRetainDays() != null && kb.getSnapshotRetainDays() > 0) {
            retainDays = kb.getSnapshotRetainDays();
            customized = true;
        }
        return new DocSnapshotPolicy(enabled, maxCount, retainDays, customized,
                customized ? DocSnapshotPolicy.SOURCE_KB : DocSnapshotPolicy.SOURCE_GLOBAL);
    }

    /**
     * 全局兜底策略（知识库未配置或不存在时使用）。
     *
     * @return 全局策略
     */
    public DocSnapshotPolicy global() {
        return new DocSnapshotPolicy(true, properties.effectiveMaxCountPerDoc(),
                properties.effectiveRetainDays(), false, DocSnapshotPolicy.SOURCE_GLOBAL);
    }
}
