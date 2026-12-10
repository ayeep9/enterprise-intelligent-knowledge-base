package com.enterprise.kb.common.doc;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import com.enterprise.kb.common.error.ErrorCode;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * 【E-03】文档分组与全局错误响应模板。
 *
 * <p>4 个分组按 <b>路径</b> 划分且互不重叠，保证 Swagger UI 不混排；<b>Actuator 端点、
 * 订阅监听、定时任务均不进入文档</b>（它们不是 {@code @RestController}，天然不参与扫描）。</p>
 *
 * <p>错误响应统一引用 E-01 的 {@code Result} 结构（code/message/detail/traceId/timestamp/path），
 * 文档只做展示模板，不改变任何接口真实返回。</p>
 *
 * @author 企业智能知识库项目组
 */
@Configuration
public class DocGroupConfig {

    /** 知识库与文档基础管理 */
    @Bean
    public GroupedOpenApi kbCoreGroup() {
        return GroupedOpenApi.builder()
                .group("kb-core")
                .displayName("kb-core 知识库与文档")
                .pathsToMatch("/api/knowledge-bases/**", "/api/documents/**", "/api/doc/**")
                .addOpenApiCustomizer(errorResponseCustomizer())
                .build();
    }

    /** 分层缓存、失效广播、预热与报表 */
    @Bean
    public GroupedOpenApi ragCacheGroup() {
        return GroupedOpenApi.builder()
                .group("rag-cache")
                .displayName("rag-cache 缓存与预热")
                .pathsToMatch("/api/rag/cache/**", "/api/rag/rewrite/**", "/api/rag/truncate/**",
                        "/api/rag/parallel/**", "/api/rag/rerank/**", "/api/rag/circuit/**", "/api/rag/slow-query/**")
                .addOpenApiCustomizer(errorResponseCustomizer())
                .build();
    }

    /** RAG 检索与检索质量 */
    @Bean
    public GroupedOpenApi ragSearchGroup() {
        return GroupedOpenApi.builder()
                .group("rag-search")
                .displayName("rag-search 检索与质量")
                .pathsToMatch("/api/rag/query", "/api/rag/query/**", "/api/rag/query-export/**",
                        "/api/rag/history/**", "/api/rag/feedback/**", "/api/rag/quality/**", "/api/rag/failure-case/**")
                .addOpenApiCustomizer(errorResponseCustomizer())
                .build();
    }

    /** 运维管理、清理任务、死信巡检与 RBAC */
    @Bean
    public GroupedOpenApi adminGroup() {
        return GroupedOpenApi.builder()
                .group("admin")
                .displayName("admin 运维与管理")
                .pathsToMatch("/api/kb/**", "/api/vector/**", "/api/rbac/**", "/api/system/**", "/api/auth/**")
                .addOpenApiCustomizer(errorResponseCustomizer())
                .build();
    }

    /**
     * 全局错误响应模板：为每个操作补齐 400/401/403/500 四个响应（已存在则不覆盖）。
     *
     * @return OpenApi 定制器
     */
    private OpenApiCustomizer errorResponseCustomizer() {
        return openApi -> {
            Components components = openApi.getComponents() == null ? new Components() : openApi.getComponents();
            components.addResponses("E01BadRequest", errorResponse("参数校验失败（HTTP 200，code=10001）"));
            components.addResponses("E01Unauthorized", errorResponse("未登录或 token 过期（HTTP 401，code=20001）"));
            components.addResponses("E01Forbidden", errorResponse("无访问权限（HTTP 403，code=20002）"));
            components.addResponses("E01ServerError", errorResponse("服务内部错误（HTTP 500，code=10002）"));
            // 把 E-01 的错误码枚举登记进文档，便于前端/网关按码建映射（仅文档schema，不改枚举实现）
            Schema<String> errorCodeSchema = new Schema<>();
            errorCodeSchema.setName("ErrorCode");
            errorCodeSchema.setType("string");
            errorCodeSchema.setDescription("E-01 统一错误码（code 取值集合）");
            errorCodeSchema.setEnum(java.util.Arrays.stream(ErrorCode.values())
                    .map(code -> String.valueOf(code.code()))
                    .toList());
            components.addSchemas("ErrorCode", errorCodeSchema);
            openApi.setComponents(components);
            if (openApi.getPaths() == null) {
                return;
            }
            // 统一暴露可选请求头 X-Trace-Id（E-02 链路追踪），只影响文档展示，方法签名零改动
            HeaderParameter traceHeader = new HeaderParameter();
            traceHeader.setName("X-Trace-Id");
            traceHeader.setRequired(false);
            traceHeader.setDescription("上游链路追踪 ID（可选）：透传后本请求全部日志与响应 traceId 均使用该值；缺省由服务端生成");
            traceHeader.setSchema(new Schema<>().type("string").example("a1b2c3d4e5f6478899aabbccddeeff00"));
            for (Map.Entry<String, PathItem> entry : openApi.getPaths().entrySet()) {
                PathItem item = entry.getValue();
                for (Operation operation : item.readOperations()) {
                    ApiResponses responses = operation.getResponses() == null ? new ApiResponses() : operation.getResponses();
                    responses.putIfAbsent("400", ref("E01BadRequest"));
                    responses.putIfAbsent("401", ref("E01Unauthorized"));
                    responses.putIfAbsent("403", ref("E01Forbidden"));
                    responses.putIfAbsent("500", ref("E01ServerError"));
                    operation.setResponses(responses);
                    boolean hasTraceHeader = operation.getParameters() != null && operation.getParameters().stream()
                            .anyMatch(p -> "X-Trace-Id".equals(p.getName()));
                    if (!hasTraceHeader) {
                        operation.addParametersItem(traceHeader);
                    }
                }
            }
        };
    }

    private ApiResponse errorResponse(String description) {
        Schema<?> schema = new Schema<>().$ref("#/components/schemas/Result");
        return new ApiResponse().description(description)
                .content(new Content().addMediaType("application/json",
                        new MediaType().schema(schema)));
    }

    private ApiResponse ref(String componentName) {
        ApiResponse response = new ApiResponse();
        response.set$ref("#/components/responses/" + componentName);
        return response;
    }
}
