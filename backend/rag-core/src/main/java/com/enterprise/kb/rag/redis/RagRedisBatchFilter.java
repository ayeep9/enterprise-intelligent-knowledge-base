package com.enterprise.kb.rag.redis;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 【P3-24】请求级批量上下文过滤器。
 *
 * <p>为什么用过滤器而不是在每个 Service 里手工 open/close：批量上下文是请求级资源，
 * 必须在**任何返回路径（含异常、超时、参数校验失败）**都能可靠清理，否则线程池复用会把
 * 上一个请求的预取值带给下一个请求（最坏情况是用 A 库的配置跑 B 库的检索）。过滤器链的 finally
 * 是唯一能保证这一点的位置。</p>
 *
 * <p>只对 RAG 检索入口生效（{@code /api/rag/}），其它接口零开销；未开启批量开关时不创建上下文。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 40)
@RequiredArgsConstructor
public class RagRedisBatchFilter extends OncePerRequestFilter {

    /** 生效路径前缀 */
    private static final String PATH_PREFIX = "/api/rag/";

    /** 批量编排服务 */
    private final RagRedisBatchPipelineService batchPipelineService;

    /** 【P3-25】写 pipeline 编排服务 */
    private final RagRedisWritePipelineService writePipelineService;

    /** 【P3-28】L2 缓存回写批量编排服务 */
    private final RagL2WriteBatchPipelineService l2WriteBatchPipelineService;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith(PATH_PREFIX)) {
            return true;
        }
        // 导出/历史等纯 DB 接口不需要 Redis 预取
        return uri.startsWith(PATH_PREFIX + "query-export") || uri.startsWith(PATH_PREFIX + "history");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean readOpened = batchPipelineService.begin();
        boolean writeOpened = writePipelineService.begin();
        // 【P3-28】L2 回写批量：依赖上面已建立的请求上下文，必须在其之后初始化
        boolean l2Opened = l2WriteBatchPipelineService.begin();
        try {
            chain.doFilter(request, response);
        } finally {
            // 【P3-28】L2 回写先刷（它的队列独立，但同样要在上下文销毁前完成）
            if (l2Opened) {
                l2WriteBatchPipelineService.end();
            }
            // 【P3-25】先刷写队列（此时上下文仍然存活），再走读侧出口销毁上下文；
            // 顺序反了会让 pending 的写命令随上下文一起丢掉。
            if (writeOpened) {
                writePipelineService.end();
            }
            if (readOpened) {
                batchPipelineService.end();
            } else {
                RagRedisBatchContext.close();
            }
        }
    }
}
