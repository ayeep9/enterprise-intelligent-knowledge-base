package com.enterprise.kb.parse.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.parse.dto.ParseDlQuery;
import com.enterprise.kb.parse.dto.ParseDlResponse;
import com.enterprise.kb.parse.dto.ParseTaskQuery;
import com.enterprise.kb.parse.dto.ParseTaskResponse;
import com.enterprise.kb.parse.entity.KbDocumentParseDl;
import com.enterprise.kb.parse.entity.KbDocumentParseTask;
import com.enterprise.kb.parse.mapper.KbDocumentParseDlMapper;
import com.enterprise.kb.parse.mapper.KbDocumentParseTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【P2-16】解析任务后台管理服务（列表 / 详情 / 手动重试 / 死信处理）。
 *
 * <p><b>为什么手动重试要"重置 + 重新入队"两件事</b>：只把状态改回排队而不投递队列，
 * 任务要等到下一轮兜底扫描才会被消费（最长一个派发间隔的延迟）；
 * 只投递队列而不重置重试计数，下一次失败会立刻再次触发死信判定，
 * 用户会觉得"点了重试根本没用"。</p>
 *
 * <p><b>幂等</b>：普通任务重试只在 {@code task_status <> 1}（非运行中）时生效，
 * 死信重试靠"删除死信行"的影响行数裁决——并发重复点击只有一个请求能拿到那一行。</p>
 *
 * <p><b>名称补齐</b>：列表与详情都会补上文档名与知识库名，采用"整页一次性批量查询"，
 * 不在循环里逐条查库（避免 N+1）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParseTaskAdminService {

    /** 分页单页上限：防止前端传超大 size 拖垮数据库 */
    private static final long PAGE_SIZE_MAX = 100L;

    private final KbDocumentParseTaskMapper taskMapper;
    private final KbDocumentParseDlMapper dlMapper;
    private final ParseTaskStateService stateService;
    private final ParseTaskScheduler scheduler;
    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;

    // ==================================================================
    // 1) 任务列表 / 详情
    // ==================================================================

    /**
     * 分页查询解析任务（支持知识库/文档/状态/创建时间区间筛选）。
     *
     * @param query 查询条件（可空）
     * @return 分页结果
     */
    public PageResult<ParseTaskResponse> page(ParseTaskQuery query) {
        ParseTaskQuery condition = query == null ? new ParseTaskQuery() : query;
        long current = condition.getCurrent() == null || condition.getCurrent() < 1 ? 1L : condition.getCurrent();
        long size = condition.getSize() == null || condition.getSize() < 1
                ? 10L : Math.min(condition.getSize(), PAGE_SIZE_MAX);

        Page<KbDocumentParseTask> page = taskMapper.selectPage(new Page<>(current, size),
                Wrappers.<KbDocumentParseTask>lambdaQuery()
                        .eq(condition.getKbId() != null, KbDocumentParseTask::getKbId, condition.getKbId())
                        .eq(condition.getDocId() != null, KbDocumentParseTask::getDocId, condition.getDocId())
                        .eq(condition.getTaskStatus() != null, KbDocumentParseTask::getTaskStatus, condition.getTaskStatus())
                        .ge(condition.getStartTime() != null, KbDocumentParseTask::getCreateTime, condition.getStartTime())
                        .le(condition.getEndTime() != null, KbDocumentParseTask::getCreateTime, condition.getEndTime())
                        .orderByDesc(KbDocumentParseTask::getId));

        Map<Long, String> docNames = documentNames(page.getRecords().stream()
                .map(KbDocumentParseTask::getDocId).toList());
        Map<Long, String> kbNames = kbNames(page.getRecords().stream()
                .map(KbDocumentParseTask::getKbId).toList());
        List<ParseTaskResponse> records = page.getRecords().stream()
                .map(task -> ParseTaskResponse.of(task,
                        docNames.get(task.getDocId()), kbNames.get(task.getKbId())))
                .toList();
        return new PageResult<>(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 查询任务详情（含完整失败堆栈）。
     *
     * @param id 任务ID
     * @return 详情
     */
    public ParseTaskResponse detail(Long id) {
        KbDocumentParseTask task = requireTask(id);
        return ParseTaskResponse.of(task,
                documentNames(List.of(task.getDocId())).get(task.getDocId()),
                kbNames(List.of(task.getKbId())).get(task.getKbId()));
    }

    // ==================================================================
    // 2) 普通任务手动重试
    // ==================================================================

    /**
     * 手动重试普通任务：重置重试计数与错误现场 → 状态回到排队 → 重新入队。
     *
     * @param id 任务ID
     * @return 重试后的任务详情
     */
    public ParseTaskResponse retry(Long id) {
        KbDocumentParseTask task = requireTask(id);
        if (task.getTaskStatus() != null && task.getTaskStatus() == KbDocumentParseTask.STATUS_RUNNING) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "任务正在执行中，请等待本次执行结束后再重试");
        }
        int updated = stateService.resetForManualRetry(id);
        if (updated == 0) {
            // 条件更新落空只有一种可能：状态在毫厘之间变成了「运行中」
            throw new BusinessException(ResultCode.PARAM_ERROR, "任务正在执行中，请等待本次执行结束后再重试");
        }
        scheduler.requeue(task.getDocId());
        log.info("解析任务已手动重置重试 | taskId={} | docId={} | 原状态={} | 原重试次数={}",
                id, task.getDocId(), task.getTaskStatus(), task.getRetryCount());
        return detail(id);
    }

    // ==================================================================
    // 3) 死信列表 / 详情 / 手动重试
    // ==================================================================

    /**
     * 分页查询解析死信。
     *
     * @param query 查询条件（可空）
     * @return 分页结果
     */
    public PageResult<ParseDlResponse> pageDeadLetters(ParseDlQuery query) {
        ParseDlQuery condition = query == null ? new ParseDlQuery() : query;
        long current = condition.getCurrent() == null || condition.getCurrent() < 1 ? 1L : condition.getCurrent();
        long size = condition.getSize() == null || condition.getSize() < 1
                ? 10L : Math.min(condition.getSize(), PAGE_SIZE_MAX);

        Page<KbDocumentParseDl> page = dlMapper.selectPage(new Page<>(current, size),
                Wrappers.<KbDocumentParseDl>lambdaQuery()
                        .eq(condition.getKbId() != null, KbDocumentParseDl::getKbId, condition.getKbId())
                        .eq(condition.getDocId() != null, KbDocumentParseDl::getDocId, condition.getDocId())
                        .ge(condition.getStartTime() != null, KbDocumentParseDl::getCreateTime, condition.getStartTime())
                        .le(condition.getEndTime() != null, KbDocumentParseDl::getCreateTime, condition.getEndTime())
                        .orderByDesc(KbDocumentParseDl::getId));

        Map<Long, String> docNames = documentNames(page.getRecords().stream()
                .map(KbDocumentParseDl::getDocId).toList());
        Map<Long, String> kbNames = kbNames(page.getRecords().stream()
                .map(KbDocumentParseDl::getKbId).toList());
        List<ParseDlResponse> records = page.getRecords().stream()
                .map(dead -> ParseDlResponse.of(dead,
                        docNames.get(dead.getDocId()), kbNames.get(dead.getKbId())))
                .toList();
        return new PageResult<>(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 查询死信详情（含完整失败堆栈）。
     *
     * @param id 死信ID
     * @return 详情
     */
    public ParseDlResponse deadLetterDetail(Long id) {
        KbDocumentParseDl dead = requireDeadLetter(id);
        return ParseDlResponse.of(dead,
                documentNames(List.of(dead.getDocId())).get(dead.getDocId()),
                kbNames(List.of(dead.getKbId())).get(dead.getKbId()));
    }

    /**
     * 手动重试死信：删除死信记录 → 复活原任务（重置计数与状态）→ 重新入队。
     *
     * @param id 死信ID
     * @return 复活后的任务详情
     */
    public ParseTaskResponse retryDeadLetter(Long id) {
        KbDocumentParseDl dead = requireDeadLetter(id);
        KbDocumentParseTask revived = stateService.reviveFromDeadLetter(id);
        if (revived == null) {
            // 事务已回滚：死信记录仍在，用户可以直接再点一次
            throw new BusinessException(ResultCode.PARAM_ERROR,
                    "死信复活失败：记录已被其它请求处理，或对应的解析任务不可用（docId=" + dead.getDocId() + "）");
        }
        scheduler.requeue(revived.getDocId());
        log.info("解析死信已手动复活 | dlId={} | taskId={} | docId={} | 原重试次数={}",
                id, revived.getId(), revived.getDocId(), dead.getRetryCount());
        return detail(revived.getId());
    }

    // ==================================================================
    // 4) 内部工具
    // ==================================================================

    /**
     * 按ID取任务，不存在时抛 10003。
     *
     * @param id 任务ID
     * @return 任务实体
     */
    private KbDocumentParseTask requireTask(Long id) {
        KbDocumentParseTask task = id == null ? null : taskMapper.selectById(id);
        if (task == null) {
            throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND, "解析任务不存在：id=" + id);
        }
        return task;
    }

    /**
     * 按ID取死信，不存在时抛 10003。
     *
     * @param id 死信ID
     * @return 死信实体
     */
    private KbDocumentParseDl requireDeadLetter(Long id) {
        KbDocumentParseDl dead = id == null ? null : dlMapper.selectById(id);
        if (dead == null) {
            throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND, "解析死信不存在：id=" + id);
        }
        return dead;
    }

    /**
     * 批量取文档名称（已逻辑删除的文档查不到，名称留空由前端展示为 "-"）。
     *
     * @param docIds 文档ID列表（可含 null）
     * @return docId → 文件名
     */
    private Map<Long, String> documentNames(List<Long> docIds) {
        Set<Long> ids = distinct(docIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> names = new HashMap<>(ids.size());
        for (KbDocument document : documentMapper.selectBatchIds(ids)) {
            names.put(document.getId(), document.getFileName());
        }
        return names;
    }

    /**
     * 批量取知识库名称。
     *
     * @param kbIds 知识库ID列表（可含 null）
     * @return kbId → 知识库名
     */
    private Map<Long, String> kbNames(List<Long> kbIds) {
        Set<Long> ids = distinct(kbIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> names = new HashMap<>(ids.size());
        for (KnowledgeBase kb : knowledgeBaseMapper.selectBatchIds(ids)) {
            names.put(kb.getId(), kb.getName());
        }
        return names;
    }

    /**
     * 去空去重。
     *
     * @param ids 原始ID列表
     * @return 去重后的ID集合
     */
    private Set<Long> distinct(List<Long> ids) {
        Set<Long> result = new HashSet<>();
        if (ids == null) {
            return result;
        }
        for (Long id : new ArrayList<>(ids)) {
            if (id != null) {
                result.add(id);
            }
        }
        return result;
    }
}
