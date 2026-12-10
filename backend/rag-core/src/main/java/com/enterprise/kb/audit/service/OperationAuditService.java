package com.enterprise.kb.audit.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.audit.dto.AuditLogResponse;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.entity.SysOperationAuditLog;
import com.enterprise.kb.audit.mapper.SysOperationAuditLogMapper;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P2-14】系统操作审计日志服务。
 *
 * <p><b>设计要点</b></p>
 * <ul>
 *     <li><b>异步落库</b>：AOP 在业务线程内采集操作人/IP/UA 后，把写库动作提交到专用线程池，
 *         不阻塞主业务请求；写库失败只记应用日志，绝不影响业务。</li>
 *     <li><b>只写不改不删</b>：本服务与 Mapper 都不提供更新/删除方法，接口层也不暴露删除入口，
 *         保证审计记录不可篡改。</li>
 *     <li><b>快照截断</b>：快照/UA/错误信息落库前统一截断，避免字段溢出（与"白名单快照"形成双层保护）。</li>
 *     <li><b>导出上限</b>：单次最多导出 {@value #EXPORT_MAX} 条，并在接口层限流。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OperationAuditService {

    /** 快照最大长度（字符） */
    private static final int SNAPSHOT_MAX = 2000;

    /** UA 最大长度 */
    private static final int UA_MAX = 500;

    /** 错误信息最大长度 */
    private static final int ERROR_MAX = 1000;

    /** 单次导出上限 */
    public static final int EXPORT_MAX = 1000;

    /** 分页单页上限 */
    private static final long PAGE_SIZE_MAX = 100L;

    private final SysOperationAuditLogMapper auditLogMapper;

    private final SysUserMapper sysUserMapper;

    private ExecutorService executor;

    @PostConstruct
    public void init() {
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "operation-audit-writer");
            thread.setDaemon(true);
            return thread;
        });
        log.info("操作审计服务已就绪 | 异步落库线程=operation-audit-writer | 单次导出上限={} 条", EXPORT_MAX);
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /**
     * 采集请求上下文并<b>异步</b>落库（必须在业务线程内调用，才能拿到 IP/UA 与安全上下文）。
     *
     * @param context 审计上下文
     */
    public void recordAsync(AuditRecordContext context) {
        fillRequestContext(context);
        context.setOperatorId(SecurityUtils.getCurrentUserIdOrNull());
        executor.submit(TraceContext.wrap(() -> save(context)));
    }

    /**
     * 采集并<b>同步</b>落库（供内部/测试使用；业务链路请使用 {@link #recordAsync}）。
     *
     * @param context 审计上下文
     */
    public void recordNow(AuditRecordContext context) {
        fillRequestContext(context);
        context.setOperatorId(SecurityUtils.getCurrentUserIdOrNull());
        save(context);
    }

    private void save(AuditRecordContext context) {
        try {
            SysOperationAuditLog entity = new SysOperationAuditLog();
            entity.setOperatorId(context.getOperatorId());
            entity.setOperatorName(resolveOperatorName(context));
            entity.setOperateTime(LocalDateTime.now());
            entity.setOperateIp(truncate(context.getOperateIp(), 64));
            entity.setUserAgent(truncate(context.getUserAgent(), UA_MAX));
            entity.setModule(truncate(context.getModule(), 64));
            entity.setAction(truncate(context.getAction(), 64));
            entity.setTargetId(context.getTargetId());
            entity.setTargetName(truncate(context.getTargetName(), 255));
            // 【P2-20】业务维度冗余列（提取不到时为 null）
            entity.setKbId(context.getKbId());
            entity.setDocId(context.getDocId());
            entity.setBeforeSnapshot(truncate(context.getBeforeSnapshot(), SNAPSHOT_MAX));
            entity.setAfterSnapshot(truncate(context.getAfterSnapshot(), SNAPSHOT_MAX));
            entity.setResult(context.getResult() == null ? "SUCCESS" : context.getResult());
            entity.setErrorMsg(truncate(context.getErrorMsg(), ERROR_MAX));
            entity.setDurationMs(context.getDurationMs());
            auditLogMapper.insert(entity);
        } catch (Exception ex) {
            // 审计失败不能影响业务
            log.error("审计日志落库失败（不影响业务） | module={} | action={} | 原因={}",
                    context.getModule(), context.getAction(), ex.getMessage());
        }
    }

    private String resolveOperatorName(AuditRecordContext context) {
        if (context.getOperatorId() == null) {
            return "anonymous";
        }
        try {
            SysUser user = sysUserMapper.selectById(context.getOperatorId());
            if (user == null) {
                return "user#" + context.getOperatorId();
            }
            String nickname = user.getNickname();
            return nickname == null || nickname.isBlank()
                    ? user.getUsername() : user.getUsername() + "(" + nickname + ")";
        } catch (Exception ex) {
            return "user#" + context.getOperatorId();
        }
    }

    private void fillRequestContext(AuditRecordContext context) {
        try {
            ServletRequestAttributes attributes =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attributes == null) {
                return;
            }
            HttpServletRequest request = attributes.getRequest();
            context.setOperateIp(clientIp(request));
            context.setUserAgent(request.getHeader("User-Agent"));
        } catch (Exception ex) {
            log.debug("审计上下文采集失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /** 取真实客户端 IP（兼容常见反向代理头） */
    private String clientIp(HttpServletRequest request) {
        for (String header : List.of("X-Forwarded-For", "X-Real-IP", "Proxy-Client-IP")) {
            String value = request.getHeader(header);
            if (value != null && !value.isBlank() && !"unknown".equalsIgnoreCase(value)) {
                int comma = value.indexOf(',');
                return comma > 0 ? value.substring(0, comma).trim() : value.trim();
            }
        }
        return request.getRemoteAddr();
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "...(truncated)";
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 分页查询审计日志。
     *
     * @param operatorId 操作人ID（可空）
     * @param module     模块（可空）
     * @param action     操作类型（可空）
     * @param kbId       【P2-20】知识库ID（可空；为空表示不做该条件过滤）
     * @param docId      【P2-20】文档ID（可空；为空表示不做该条件过滤）
     * @param startTime  起始时间（可空）
     * @param endTime    结束时间（可空）
     * @param current    页码
     * @param size       每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<AuditLogResponse> page(Long operatorId, String module, String action,
                                             Long kbId, Long docId,
                                             LocalDateTime startTime, LocalDateTime endTime,
                                             long current, long size) {
        Page<SysOperationAuditLog> page = new Page<>(Math.max(1L, current),
                Math.min(PAGE_SIZE_MAX, Math.max(1L, size)));
        Page<SysOperationAuditLog> result = auditLogMapper.selectPage(page, queryWrapper(
                operatorId, module, action, kbId, docId, startTime, endTime));
        return PageResult.of(result, AuditLogResponse::of);
    }

    /**
     * 审计日志详情（含完整前后快照）。
     *
     * @param id 日志ID
     * @return 详情
     */
    public AuditLogResponse detail(Long id) {
        SysOperationAuditLog entity = id == null ? null : auditLogMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND, "审计日志不存在：id=" + id);
        }
        return AuditLogResponse.of(entity);
    }

    /**
     * 导出筛选后的审计日志为 CSV（UTF-8 BOM，Excel 可直接打开）。
     *
     * <p><b>如实说明</b>：项目当前没有 Excel 依赖（POI/EasyExcel 均未引入），
     * 为避免为一个导出功能引入新的重量级依赖，这里导出 <b>CSV</b>（含 BOM，中文不乱码，Excel 可直接打开）。
     * 如需真正的 .xlsx，应显式引入 EasyExcel 或 POI 后再替换本方法实现。</p>
     *
     * <p><b>【P2-20】表头新增两列</b>：{@code 知识库ID}、{@code 文档ID}（紧跟"业务对象名称"，
     * 与列表页的列顺序一致），历史记录该两列为空。</p>
     *
     * @param operatorId 操作人ID（可空）
     * @param module     模块（可空）
     * @param action     操作类型（可空）
     * @param kbId       知识库ID（可空）
     * @param docId      文档ID（可空）
     * @param startTime  起始时间（可空）
     * @param endTime    结束时间（可空）
     * @return CSV 内容
     */
    public String exportCsv(Long operatorId, String module, String action,
                            Long kbId, Long docId,
                            LocalDateTime startTime, LocalDateTime endTime) {
        Page<SysOperationAuditLog> page = new Page<>(1L, EXPORT_MAX);
        List<SysOperationAuditLog> rows = auditLogMapper.selectPage(page, queryWrapper(
                operatorId, module, action, kbId, docId, startTime, endTime)).getRecords();

        StringBuilder sb = new StringBuilder("\uFEFF"); // UTF-8 BOM，Excel 识别中文
        sb.append("日志ID,操作人,操作时间,操作IP,模块,操作类型,业务对象ID,业务对象名称,")
                .append("知识库ID,文档ID,操作结果,耗时(ms),错误信息\n");
        for (SysOperationAuditLog row : rows) {
            sb.append(csv(row.getId())).append(',')
                    .append(csv(row.getOperatorName())).append(',')
                    .append(csv(row.getOperateTime() == null ? null : row.getOperateTime().toString())).append(',')
                    .append(csv(row.getOperateIp())).append(',')
                    .append(csv(row.getModule())).append(',')
                    .append(csv(row.getAction())).append(',')
                    .append(csv(row.getTargetId())).append(',')
                    .append(csv(row.getTargetName())).append(',')
                    .append(csv(row.getKbId())).append(',')
                    .append(csv(row.getDocId())).append(',')
                    .append(csv(row.getResult())).append(',')
                    .append(csv(row.getDurationMs())).append(',')
                    .append(csv(row.getErrorMsg())).append('\n');
        }
        log.info("审计日志导出 | 条数={} | module={} | action={} | operatorId={} | kbId={} | docId={}",
                rows.size(), module, action, operatorId, kbId, docId);
        return sb.toString();
    }

    private com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SysOperationAuditLog> queryWrapper(
            Long operatorId, String module, String action,
            Long kbId, Long docId,
            LocalDateTime startTime, LocalDateTime endTime) {
        return Wrappers.<SysOperationAuditLog>lambdaQuery()
                .eq(operatorId != null, SysOperationAuditLog::getOperatorId, operatorId)
                .eq(module != null && !module.isBlank(), SysOperationAuditLog::getModule, module)
                .eq(action != null && !action.isBlank(), SysOperationAuditLog::getAction, action)
                // 【P2-20】业务维度精确筛选：为空即"不附加该条件"，
                // 因此历史存量记录（kb_id/doc_id 为 NULL）在未筛选时不会被错误过滤掉
                .eq(kbId != null, SysOperationAuditLog::getKbId, kbId)
                .eq(docId != null, SysOperationAuditLog::getDocId, docId)
                .ge(startTime != null, SysOperationAuditLog::getOperateTime, startTime)
                .le(endTime != null, SysOperationAuditLog::getOperateTime, endTime)
                .orderByDesc(SysOperationAuditLog::getOperateTime)
                .orderByDesc(SysOperationAuditLog::getId);
    }

    /** CSV 字段转义（逗号/引号/换行） */
    private String csv(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value).replace("\r", " ").replace("\n", " ");
        if (text.contains(",") || text.contains("\"")) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }
}
