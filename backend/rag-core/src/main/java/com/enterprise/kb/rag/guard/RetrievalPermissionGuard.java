package com.enterprise.kb.rag.guard;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.vector.dto.SearchHit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 【P3-01】RAG 检索前置资源权限校验 + 召回后二次校验。
 *
 * <p><b>为什么要有这一层</b>：{@code RetrievalService} 已经把"用户可见知识库集合"下推到
 * Milvus 做标量过滤，但那是<b>范围收窄</b>（静默丢弃无权 kbId），存在三个缺口：</p>
 * <ol>
 *     <li><b>越权尝试没有痕迹</b>：请求了别人的私有库只被静默忽略，审计里查不到；</li>
 *     <li><b>全量越权不报错</b>：用户只请求了一个无权知识库时，得到的是"空结果"而不是
 *         "无权限"——既误导用户，也掩盖了探测行为；</li>
 *     <li><b>缺少召回后的兜底</b>：向量库里的标量字段一旦与 MySQL 不一致（历史脏数据、
 *         迁移写入错误），只靠下推过滤就会把无权分片送给 LLM。</li>
 * </ol>
 *
 * <p>因此本组件做两件事，<b>都在检索链路的两端，不改任何检索/重排算法</b>：</p>
 * <ul>
 *     <li>{@link #resolveScope(List)} 入口前置校验：把请求范围与可见集合求交集；
 *         全量无权 → 抛 30019 并写审计；部分无权 → 收窄范围并写审计（如实记录越权尝试）；</li>
 *     <li>{@link #filterHits(List, List)} 召回后二次校验：逐条核对 chunk 所属知识库/文档
 *         是否在可见范围内，剔除不通过的分片并计数（供指标与详细日志使用）。</li>
 * </ul>
 *
 * <p><b>公共知识库按原有逻辑放行</b>：可见集合由 {@code KbMembershipService} 计算，
 * 它本身就包含"公开库 + 自己的 + 被授权的"，这里不重复实现可见性规则。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalPermissionGuard {

    /** 审计模块名 */
    public static final String AUDIT_MODULE = "RETRIEVAL";

    /** 审计动作：检索越权被拦截（全量无权） */
    public static final String AUDIT_ACCESS_DENIED = "RETRIEVAL_ACCESS_DENIED";

    /** 审计动作：检索范围被收窄（部分无权） */
    public static final String AUDIT_SCOPE_NARROWED = "RETRIEVAL_SCOPE_NARROWED";

    /** 审计结果：失败 */
    private static final String RESULT_FAIL = "FAIL";

    /** 审计结果：成功（范围收窄但仍给出结果） */
    private static final String RESULT_SUCCESS = "SUCCESS";

    /** 审计里查询文本的截断长度（避免把长文本整段写进审计表） */
    private static final int QUERY_MAX = 120;

    private final KbMembershipService kbMembershipService;

    private final OperationAuditService auditService;

    /**
     * 入口前置校验：计算本次检索真正允许的范围。
     *
     * @param requestedKbIds 请求限定的知识库ID（可为空=全部可见库）
     * @return 允许检索的知识库ID列表（可能为空列表=用户没有任何可见库）
     * @throws BusinessException 请求的知识库全部无权访问时抛出 30019（并写审计）
     */
    public List<Long> resolveScope(List<Long> requestedKbIds) {
        return resolveScope(requestedKbIds, null);
    }

    /**
     * 入口前置校验（可指定查询文本，仅用于审计留痕）。
     *
     * @param requestedKbIds 请求限定的知识库ID（可为空）
     * @param query          查询文本（可空，仅用于审计，内部截断）
     * @return 允许检索的知识库ID列表
     * @throws BusinessException 全量无权时抛出 30019
     */
    public List<Long> resolveScope(List<Long> requestedKbIds, String query) {
        Long userId = SecurityUtils.getCurrentUserIdOrNull();
        List<Long> accessible = kbMembershipService.listAccessibleKbIds(userId);
        List<Long> requested = requestedKbIds == null ? List.of()
                : requestedKbIds.stream().filter(Objects::nonNull).distinct().toList();

        if (requested.isEmpty()) {
            // 未限定范围：可检索范围就是"用户可见集合"（公共库已在其中，按原有逻辑放行）
            return accessible == null ? List.of() : accessible;
        }

        Set<Long> accessibleSet = accessible == null ? Set.of() : new HashSet<>(accessible);
        List<Long> allowed = requested.stream().filter(accessibleSet::contains).toList();
        List<Long> denied = requested.stream().filter(id -> !accessibleSet.contains(id)).toList();

        if (allowed.isEmpty()) {
            // 全量越权：明确报错 + 审计（这是"无权限"而不是"没搜到"）
            writeAudit(AUDIT_ACCESS_DENIED, RESULT_FAIL, query, requested, allowed, denied,
                    "请求检索的知识库均不在当前用户权限范围内");
            throw new BusinessException(ResultCode.RAG_KB_ACCESS_DENIED);
        }
        if (!denied.isEmpty()) {
            // 部分越权：收窄范围继续服务，但如实留痕
            writeAudit(AUDIT_SCOPE_NARROWED, RESULT_SUCCESS, query, requested, allowed, denied,
                    "请求中部分知识库无权访问，已从检索范围中剔除");
            log.warn("【P3-01】检索范围被收窄 | userId={} | 请求={} | 允许={} | 剔除={}",
                    userId, requested, allowed, denied);
        }
        return allowed;
    }

    /**
     * 召回后二次校验：剔除用户无权访问的知识库/文档分片。
     *
     * @param hits      召回（重排后）的命中项
     * @param scope     允许检索的知识库范围（{@link #resolveScope} 的结果）
     * @return 过滤结果（保留项 + 剔除计数 + 剔除明细，供指标与详细日志使用）
     */
    public FilterResult filterHits(List<SearchHit> hits, List<Long> scope) {
        if (hits == null || hits.isEmpty()) {
            return new FilterResult(List.of(), 0, List.of());
        }
        Set<Long> scopeSet = scope == null ? Set.of() : new HashSet<>(scope);
        List<SearchHit> kept = new ArrayList<>(hits.size());
        List<String> removed = new ArrayList<>();
        for (SearchHit hit : hits) {
            if (hit.getKbId() == null || !scopeSet.contains(hit.getKbId())) {
                // 兜底拦截：说明向量库标量字段与实际权限不一致（脏数据/历史写入），绝不能送给 LLM
                removed.add("chunkId=" + hit.getChunkId() + ",kbId=" + hit.getKbId() + ",原因=知识库不在可见范围");
                log.warn("【P3-01】召回后二次校验剔除分片 | chunkId={} | docId={} | kbId={} | 可见范围={}",
                        hit.getChunkId(), hit.getDocId(), hit.getKbId(), scopeSet);
                continue;
            }
            kept.add(hit);
        }
        if (removed.isEmpty()) {
            return new FilterResult(kept, 0, List.of());
        }
        return new FilterResult(kept, removed.size(), removed);
    }

    /**
     * 写越权审计（复用既有审计表，不新增表结构）。
     *
     * @param action    动作
     * @param result    结果
     * @param userId    操作人ID
     * @param query     查询文本（可空）
     * @param requested 请求的知识库ID
     * @param allowed   允许的知识库ID
     * @param denied    被拒绝的知识库ID
     * @param errorMsg  说明
     */
    private void writeAudit(String action, String result, String query,
                            List<Long> requested, List<Long> allowed, List<Long> denied, String errorMsg) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setOperatorName(SecurityUtils.getLoginUserOrNull() == null
                    ? null : SecurityUtils.getLoginUserOrNull().getUsername());
            context.setModule(AUDIT_MODULE);
            context.setAction(action);
            context.setTargetName(truncate(query));
            context.setBeforeSnapshot("{\"requestedKbIds\":" + requested + "}");
            context.setAfterSnapshot("{\"allowedKbIds\":" + allowed + ",\"deniedKbIds\":" + denied + "}");
            context.setResult(result);
            context.setErrorMsg(errorMsg);
            // 走异步落库：与既有业务埋点一致（审计不阻塞检索链路；operatorId/IP/UA 由审计组件补齐）
            auditService.recordAsync(context);
        } catch (Exception ex) {
            // 审计失败绝不能影响检索主流程
            log.warn("【P3-01】检索越权审计写入失败（忽略） | action={} | 原因={}", action, ex.getMessage());
        }
    }

    /**
     * 截断查询文本。
     *
     * @param query 原文
     * @return 截断后的文本
     */
    private String truncate(String query) {
        if (query == null) {
            return null;
        }
        String stripped = query.strip();
        return stripped.length() <= QUERY_MAX ? stripped : stripped.substring(0, QUERY_MAX) + "…";
    }

    /**
     * 召回后过滤结果。
     *
     * @param hits        保留的命中项
     * @param filteredCount 被剔除条数
     * @param removedDetail 剔除明细（已截断的简短描述，供日志与指标标签使用）
     * @author 企业智能知识库项目组
     */
    public record FilterResult(List<SearchHit> hits, int filteredCount, List<String> removedDetail) {
    }
}
