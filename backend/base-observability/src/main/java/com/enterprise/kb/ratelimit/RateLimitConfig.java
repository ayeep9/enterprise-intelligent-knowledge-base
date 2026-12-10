package com.enterprise.kb.ratelimit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;
import java.util.Objects;

/**
 * 限流拦截器注册（阶段8）。
 *
 * <p><b>为什么限流只挂在部分路径上</b>：限流的目标是保护高成本接口
 * （问答、检索、Agent——每次都要 Embedding + 向量检索 + 可能的大模型调用）。
 * 若对所有接口一律限流，前端的状态轮询（上传后轮询解析进度）会把自己撞在限流上，
 * 表现为"上传好好的，进度突然刷不出来"。因此把路径范围做成配置项，
 * 默认只覆盖三类高成本接口。</p>
 *
 * <p><b>阈值与窗口为什么不在这里</b>：它们属于"拦截器的执行参数"，直接绑在拦截器上
 * （{@code @Value}）；这里只负责"挂到哪些路径"这一 MVC 注册职责。
 * 两者分开也顺带避免了 {@code 配置类 ←→ 拦截器} 的构造循环依赖。</p>
 *
 * <p><b>【P2-17】路径集合的配置来源</b>：由 {@link RateLimitProperties}
 * （{@code @ConfigurationProperties(prefix = "kb.ratelimit")}）绑定
 * {@code kb.ratelimit.path-patterns}。原先这里写的是
 * {@code @Value("${kb.ratelimit.path-patterns:}")}，它<b>绑不上 YAML 数组</b>
 * （YAML 列表在 Environment 里是 {@code path-patterns[0]/[1]} 索引键），
 * 于是配置永远不生效、始终使用 {@link #DEFAULT_PATTERNS}。改用 ConfigurationProperties 后
 * YAML 列表可用，且未配置时依旧回落到内置默认集合（行为与修复前一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class RateLimitConfig implements WebMvcConfigurer {

    /**
     * 默认限流路径：问答 / Agent / RAG 检索，以及各阶段累积的写入口
     * （向量死信重试与批量、计数全量重算、回收站批量、审计导出、解析任务重试）。
     *
     * <p>仅在 {@code kb.ratelimit.path-patterns} 未配置时生效（"不配置也安全"）。
     * 一旦显式配置该键，即以配置为准、<b>完全接管</b>——刻意不做合并：Spring 的列表是
     * <b>按下标</b>跨配置源合并的，自定义列表较短时会把默认集合的尾部项带进来，
     * 得到"半默认半自定义"的结果（P2-17 文档有完整根因分析）。</p>
     */
    public static final List<String> DEFAULT_PATTERNS = List.of(
            "/api/chat/**", "/api/agent/**", "/api/rag/**",
            "/api/vector/dead-letters/*/retry", "/api/vector/dead-letters/retry-batch",
            // 【P2-08】只对"全量计数重算"限流：它是最高开销操作（遍历所有知识库）。
            // 刻意不匹配 /api/kb/count/recalc/*——否则会把状态轮询接口 /status 一起限流，
            // 前端轮询进度会直接拿到 429；单库重算本身是毫秒级，且已由分布式锁 + 幂等保护
            //（重复提交只返回当前任务状态，不产生额外开销）。
            "/api/kb/count/recalc/all",
            // 【P2-10】死信批量操作的三个写入口（重试会真实调用 Milvus；归档/删除会批量写库）。
            // 只匹配三个 POST 路径，刻意不匹配 /api/vector/dead-letters/batch/status/*（轮询接口），
            // 避免前端轮询进度时被限流（P2-08 的教训）。
            "/api/vector/dead-letters/batch/retry",
            "/api/vector/dead-letters/batch/archive",
            "/api/vector/dead-letters/batch/remove",
            // 【P2-11】死信清理只对"手动触发清理"限流（批量物理删除，属高开销写操作）；
            // 配置查询 /clean/config 与日志查询 /clean/log 是读接口，刻意不限流。
            "/api/vector/dead-letters/clean/run",
            // 【P2-12】回收站两个批量写入口（批量恢复/批量永久删除）；
            // 列表、详情与批量任务进度均为读接口，刻意不限流。
            "/api/kb/recycle/batch/restore",
            "/api/kb/recycle/batch/remove",
            // 【P2-13】文档回收站两个批量写入口；列表、详情与任务进度为读接口，刻意不限流。
            "/api/doc/recycle/batch/restore",
            "/api/doc/recycle/batch/remove",
            // 【P6-03】回收站单条向量补偿：会真实调用 Milvus 并可能写死信，
            // 与死信重试同属"手动触发的重操作"，必须限流（列表/详情/预览仍不限流）。
            "/api/doc/recycle/*/vector-compensate",
            // 【P2-14】审计日志导出限流（大量导出会消耗服务器资源）；查询/详情为读接口不限流。
            "/api/audit/log/export",
            // 【P2-16】解析任务/死信的两个人工重试入口：都会真实触发解析（读对象存储 + Tika + 批量写库），
            // 必须限流防止管理员误点或脚本刷接口；列表与详情是读接口，刻意不限流。
            "/api/parse/task/*/retry",
            "/api/parse/dl/*/retry");

    private final RateLimitInterceptor rateLimitInterceptor;

    /** 【P2-17】路径模式配置（YAML 列表可正常绑定；空表示使用内置默认集合） */
    private final RateLimitProperties rateLimitProperties;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        List<String> patterns = resolvePathPatterns();
        registry.addInterceptor(rateLimitInterceptor)
                .addPathPatterns(patterns)
                // 排在鉴权之后（order 越大越靠后执行）：限流需要 userId，
                // 而 userId 由 Spring Security 的过滤器在进入 MVC 之前就已填好
                .order(0);
        boolean fromConfig = rateLimitProperties.getPathPatterns() != null
                && !rateLimitProperties.getPathPatterns().isEmpty();
        log.info("接口限流已注册 | 路径来源={} | 路径模式={}",
                fromConfig ? "外部配置(kb.ratelimit.path-patterns)" : "内置默认(未配置该键)", patterns);
    }

    /**
     * 解析实际生效的限流路径。
     *
     * <p>显式配置优先（去空白、去重、保序）；未配置或配置项全为空白时回落到
     * {@link #DEFAULT_PATTERNS}——避免"配置写错 → 一个接口都不限流"这种更危险的失效方式。</p>
     *
     * @return 生效的路径模式
     */
    public List<String> resolvePathPatterns() {
        List<String> configured = rateLimitProperties.getPathPatterns();
        if (configured == null || configured.isEmpty()) {
            return DEFAULT_PATTERNS;
        }
        List<String> cleaned = configured.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(pattern -> !pattern.isEmpty())
                .distinct()
                .toList();
        return cleaned.isEmpty() ? DEFAULT_PATTERNS : cleaned;
    }
}
