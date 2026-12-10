package com.enterprise.kb.audit.aspect;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.audit.support.AuditPayloadSupport;
import com.enterprise.kb.audit.support.AuditSnapshotSupport;
import com.enterprise.kb.audit.support.AuditSubjectResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.stereotype.Component;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.multipart.MultipartFile;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 【P2-14 / P2-15】操作审计 AOP 切面。
 *
 * <p><b>非侵入式</b>：只拦截标注了 {@link AuditLog} 的类或方法（方法级优先），
 * 不修改任何业务 Service 主流程；异常照常向上抛出（审计不改变业务语义）。</p>
 *
 * <p><b>P2-15 类级埋点</b>：支持在 Controller 类上标注，此时该类全部接口都会被审计，
 * 操作类型自动派生为 {@code HTTP方法_方法名大写}（如 {@code POST_CREATE}）。</p>
 *
 * <p><b>失败也记录</b>：业务抛异常时仍写审计记录并标记 {@code result=FAIL}，
 * 附带"异常类名 + 消息"。</p>
 *
 * <p><b>【P2-17】响应体安全的快照采集</b>：流式/资源型/二进制返回值（文件下载的
 * {@code ResponseEntity<InputStreamResource>} 就是典型）<b>不</b>采集 body 快照——
 * 采集走 Jackson 序列化会读取输入流，导致 Spring 写响应时抛
 * {@code InputStream has already been read}。同时新增接口级开关
 * {@link AuditLog#snapshot()}，可整体关闭某个接口的快照采集。
 * 其余审计信息（操作人/IP/耗时/入参摘要/前快照/结果）一律保持不变。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class OperationAuditAspect {

    /** 入参摘要最大长度 */
    private static final int ARGS_MAX = 800;

    private final OperationAuditService auditService;

    private final AuditSnapshotSupport snapshotSupport;

    /** 【P2-20】业务维度（kbId/docId）自动提取器 */
    private final AuditSubjectResolver subjectResolver;

    private final ObjectMapper objectMapper;

    /**
     * 拦截类级或方法级 {@link AuditLog} 标注的接口。
     *
     * @param joinPoint 连接点
     * @return 业务返回值
     * @throws Throwable 业务异常原样抛出
     */
    @Around("@within(com.enterprise.kb.audit.annotation.AuditLog) "
            + "|| @annotation(com.enterprise.kb.audit.annotation.AuditLog)")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        AuditLog auditLog = resolveAnnotation(joinPoint);
        if (auditLog == null) {
            return joinPoint.proceed();
        }

        long startedAt = System.currentTimeMillis();
        Long targetId = resolveTargetId(joinPoint, auditLog);
        // 入参摘要始终采集（它属于"操作事实"，不是业务快照）
        String args = argsSummary(joinPoint);
        // 执行前对象快照：接口级开关关闭时不采集
        String before = auditLog.snapshot()
                ? snapshotSupport.snapshot(auditLog.snapshotType(), targetId) : null;
        AuditRecordContext context = new AuditRecordContext();
        context.setModule(auditLog.module());
        context.setAction(resolveAction(auditLog, joinPoint));
        context.setTargetId(targetId);
        context.setTargetName(auditLog.targetName().isBlank() ? null : auditLog.targetName());
        context.setBeforeSnapshot(merge(before, args));

        try {
            Object result = joinPoint.proceed();
            context.setResult("SUCCESS");
            // 【P2-17】流式/资源型/二进制返回值不采集 body 快照：序列化会读取输入流，
            // 导致消息转换器再读时抛 "InputStream has already been read"（下载接口 500）
            context.setAfterSnapshot(resolveAfterSnapshot(auditLog, result));
            // 【P2-20】提取业务维度（知识库/文档），提取失败置 NULL，绝不影响业务
            applySubject(context, auditLog, joinPoint.getArgs(), result, targetId);
            context.setDurationMs(System.currentTimeMillis() - startedAt);
            auditService.recordAsync(context);
            return result;
        } catch (Throwable ex) {
            context.setResult("FAIL");
            context.setErrorMsg(ex.getClass().getName() + ": " + ex.getMessage());
            // 失败路径同样尽力提取（此时没有返回值，只能靠入参/URI/对象类型）
            applySubject(context, auditLog, joinPoint.getArgs(), null, targetId);
            context.setDurationMs(System.currentTimeMillis() - startedAt);
            auditService.recordAsync(context);
            throw ex;
        }
    }

    /**
     * 【P2-20】把业务维度写入审计上下文。
     *
     * <p>{@link AuditSubjectResolver} 自身已保证不抛异常；这里再包一层，
     * 确保"审计采集"在任何情况下都不会影响主业务流程。</p>
     *
     * @param context   审计上下文
     * @param auditLog  注解（提供 snapshotType）
     * @param args      方法入参
     * @param result    返回值（失败路径为 null）
     * @param targetId  注解声明的业务对象ID
     */
    private void applySubject(AuditRecordContext context, AuditLog auditLog,
                              Object[] args, Object result, Long targetId) {
        try {
            AuditSubjectResolver.AuditSubject subject = subjectResolver.resolve(auditLog, args, result, targetId);
            context.setKbId(subject.kbId());
            context.setDocId(subject.docId());
        } catch (Exception ex) {
            log.debug("审计业务维度采集异常（忽略，字段留空） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 解析执行后快照。
     *
     * <p>三层取舍（顺序即优先级）：</p>
     * <ol>
     *     <li>接口级 {@link AuditLog#snapshot()} = false → 不采集（显式关闭）；</li>
     *     <li>返回值属于流式/资源型/二进制 → 不采集，写一条"已跳过"说明
     *         （见 {@link AuditPayloadSupport}）；</li>
     *     <li>其余 → 常规 JSON 快照，行为与 P2-14/P2-15 完全一致。</li>
     * </ol>
     *
     * @param auditLog 注解
     * @param result   业务返回值
     * @return 快照文本；不采集时返回 null 或跳过说明
     */
    private String resolveAfterSnapshot(AuditLog auditLog, Object result) {
        if (!auditLog.snapshot()) {
            return null;
        }
        if (AuditPayloadSupport.shouldSkipBodySnapshot(result)) {
            String type = AuditPayloadSupport.unwrapBody(result).getClass().getSimpleName();
            log.debug("跳过流式/二进制返回值的审计快照（避免读取响应体） | type={}", type);
            return AuditPayloadSupport.skippedMarker("STREAMING_OR_BINARY_RESPONSE:" + type);
        }
        return toJson(result);
    }

    /** 方法级注解优先，其次类级注解 */
    private AuditLog resolveAnnotation(ProceedingJoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        AuditLog onMethod = method.getAnnotation(AuditLog.class);
        if (onMethod != null) {
            return onMethod;
        }
        Class<?> targetClass = joinPoint.getTarget() == null
                ? method.getDeclaringClass() : joinPoint.getTarget().getClass();
        return targetClass.getAnnotation(AuditLog.class);
    }

    /** 操作类型：注解显式指定优先，否则按"HTTP 方法 + 方法名"派生 */
    private String resolveAction(AuditLog auditLog, ProceedingJoinPoint joinPoint) {
        if (auditLog.action() != null && !auditLog.action().isBlank()) {
            return auditLog.action();
        }
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        String httpMethod = null;
        if (method.isAnnotationPresent(PostMapping.class)) {
            httpMethod = "POST";
        } else if (method.isAnnotationPresent(PutMapping.class)) {
            httpMethod = "PUT";
        } else if (method.isAnnotationPresent(DeleteMapping.class)) {
            httpMethod = "DELETE";
        } else if (method.isAnnotationPresent(PatchMapping.class)) {
            httpMethod = "PATCH";
        } else if (method.isAnnotationPresent(GetMapping.class)) {
            httpMethod = "GET";
        }
        String name = method.getName().toUpperCase();
        return httpMethod == null ? name : httpMethod + "_" + name;
    }

    /** 取业务对象ID（注解声明的参数下标） */
    private Long resolveTargetId(ProceedingJoinPoint joinPoint, AuditLog auditLog) {
        int index = auditLog.targetIdIndex();
        if (index < 0) {
            return null;
        }
        Object[] args = joinPoint.getArgs();
        if (index >= args.length) {
            return null;
        }
        Object value = args[index];
        if (value instanceof Number number) {
            return number.longValue();
        }
        return null;
    }

    /** 入参摘要（过滤 Servlet/文件等不可序列化对象） */
    private String argsSummary(ProceedingJoinPoint joinPoint) {
        List<Object> printable = new ArrayList<>();
        for (Object arg : joinPoint.getArgs()) {
            if (arg == null || arg instanceof ServletRequest || arg instanceof ServletResponse
                    || arg instanceof MultipartFile || arg instanceof BindingResult) {
                continue;
            }
            printable.add(arg);
        }
        if (printable.isEmpty()) {
            return null;
        }
        String json = toJson(printable);
        if (json == null) {
            return null;
        }
        return json.length() <= ARGS_MAX ? json : json.substring(0, ARGS_MAX) + "...(truncated)";
    }

    private String merge(String before, String args) {
        if (before == null) {
            return args;
        }
        return args == null ? before : before + " | args=" + args;
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            log.debug("审计快照序列化失败（忽略） | 原因={}", ex.getMessage());
            return null;
        }
    }
}
