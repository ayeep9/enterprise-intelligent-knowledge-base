package com.enterprise.kb.infrastructure.async;

import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.common.web.TraceIdFilter;
import lombok.extern.slf4j.Slf4j;
import com.enterprise.kb.common.trace.TraceContext;
import org.springframework.core.task.TaskDecorator;
import org.springframework.lang.NonNull;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 上下文传递装饰器：把提交任务线程的「traceId + 登录用户」带到异步线程。
 *
 * <p><b>为什么必须做这件事</b>（这是阶段 1 就登记、一直拖到现在的技术债）：</p>
 * <ul>
 *     <li><b>MDC 是 ThreadLocal</b>：异步线程拿不到提交线程的 traceId，
 *         于是「一次请求串起所有日志」的能力在异步环节断掉，异步日志全是空 traceId</li>
 *     <li><b>SecurityContext 也是 ThreadLocal</b>：异步线程里
 *         {@code SecurityUtils.getCurrentUserId()} 返回 null，
 *         导致审计字段 {@code create_by/update_by} 填不上，
 *         更严重的是"谁能解析这个文档"的权限判断会静默失效</li>
 * </ul>
 *
 * <p><b>为什么复制而不是直接传引用</b>：{@code SecurityContextHolder.getContext()}
 * 返回的是可变对象，多线程共享同一实例会有可见性与串改风险。
 * 因此新建一个空的 SecurityContext，只把 Authentication 复制进去。</p>
 *
 * <p><b>为什么要在 finally 里清理</b>：线程池的线程会被复用，
 * 不清理会把上一个任务的 traceId 与登录身份带给下一个任务——
 * 这类污染极难排查，必须从源头杜绝。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class ContextCopyingTaskDecorator implements TaskDecorator {

    @Override
    @NonNull
    public Runnable decorate(@NonNull Runnable runnable) {
        // 在「提交任务的线程」上抓取上下文快照
        String traceId = TraceContext.currentOrNull();
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        return () -> {
            try {
                TraceContext.bind(traceId);
                if (authentication != null) {
                    SecurityContext context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(authentication);
                    SecurityContextHolder.setContext(context);
                }
                runnable.run();
            } finally {
                TraceContext.clear();
                SecurityContextHolder.clearContext();
            }
        };
    }
}
