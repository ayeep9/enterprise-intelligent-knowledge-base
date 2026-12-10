package com.enterprise.kb.parse.support;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.document.service.ParseTaskOwnershipChecker;
import com.enterprise.kb.parse.config.ParseTaskProperties;
import com.enterprise.kb.parse.entity.KbDocumentParseTask;
import com.enterprise.kb.parse.mapper.KbDocumentParseTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【P2-16】归属判定的实现（供旧看门狗做"只对账无任务文档"的降级）。
 *
 * <p>实现刻意只依赖任务表 Mapper 与配置，不依赖调度器本身：
 * 依赖调度器会形成
 * {@code DocumentParseRecoveryService → 判定器 → 调度器 → DocumentParseService → DocumentParseRecoveryService}
 * 的构造器循环，应用直接起不来。</p>
 *
 * <p><b>查询失败时的立场</b>：抛异常不做静默兜底——如果这里返回 false，
 * 看门狗会把"其实归调度器管"的文档误判为自己的责任并标记失败，
 * 宁可让本轮看门狗整体失败（记 ERROR 日志），也不能制造错误的状态流转。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ParseTaskOwnershipCheckerImpl implements ParseTaskOwnershipChecker {

    /** 活跃状态：排队 / 运行 / 可重试失败 / 超时 */
    private static final List<Integer> ACTIVE_STATUS = List.of(
            KbDocumentParseTask.STATUS_QUEUED,
            KbDocumentParseTask.STATUS_RUNNING,
            KbDocumentParseTask.STATUS_FAILED_RETRY,
            KbDocumentParseTask.STATUS_TIMEOUT);

    private final KbDocumentParseTaskMapper taskMapper;
    private final ParseTaskProperties properties;

    @Override
    public boolean isSchedulerEnabled() {
        return properties.isEnabled();
    }

    @Override
    public boolean hasActiveTask(Long documentId) {
        if (documentId == null) {
            return false;
        }
        Long count = taskMapper.selectCount(Wrappers.<KbDocumentParseTask>lambdaQuery()
                .eq(KbDocumentParseTask::getDocId, documentId)
                .in(KbDocumentParseTask::getTaskStatus, ACTIVE_STATUS));
        return count != null && count > 0;
    }
}
