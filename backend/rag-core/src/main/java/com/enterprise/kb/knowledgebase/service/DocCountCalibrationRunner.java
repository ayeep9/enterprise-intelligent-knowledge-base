package com.enterprise.kb.knowledgebase.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.knowledgebase.config.DocCountProperties;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【P2-07】文档计数一次性校准（存量数据兼容）。
 *
 * <p><b>为什么需要</b>：改造后查询侧优先读 Redis 计数。若存量知识库的 Redis 键不存在，
 * 查询会降级读数据库（正确但无法反映运行期增量）；更重要的是同步任务需要一个基线，
 * 否则第一次同步会把"Redis 从 0 开始累加"的值当成真实文档数写回数据库。</p>
 *
 * <p><b>幂等性</b>：仅对"Redis 中不存在的键"写入数据库当前值（{@code SETNX} 语义）。
 * 因此：</p>
 * <ul>
 *     <li>重复启动不会覆盖运行期已经累加的计数；</li>
 *     <li>多实例同时启动时只有一个实例写入成功，其余跳过；</li>
 *     <li>校准失败（Redis 不可用）只告警，不影响应用启动。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocCountCalibrationRunner implements ApplicationRunner {

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    private final DocCountRedisStore redisStore;

    private final DocCountProperties properties;

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.isCalibrateOnStartup()) {
            log.info("文档计数启动校准已关闭（kb.doc-count.calibrate-on-startup=false）");
            return;
        }
        try {
            List<KnowledgeBase> bases = knowledgeBaseMapper.selectList(
                    Wrappers.<KnowledgeBase>lambdaQuery()
                            .select(KnowledgeBase::getId, KnowledgeBase::getDocCount));
            int initialized = 0;
            for (KnowledgeBase base : bases) {
                long databaseCount = base.getDocCount() == null ? 0L : base.getDocCount();
                if (redisStore.initializeIfAbsent(base.getId(), databaseCount)) {
                    initialized++;
                }
            }
            log.info("文档计数校准完成（幂等：仅补齐缺失键） | 知识库数={} | 本次初始化={}",
                    bases.size(), initialized);
        } catch (Exception ex) {
            log.error("文档计数校准失败（不影响应用启动；查询将降级读数据库） | 原因={}", ex.getMessage(), ex);
        }
    }
}
