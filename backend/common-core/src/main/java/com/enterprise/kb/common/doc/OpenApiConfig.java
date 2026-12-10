package com.enterprise.kb.common.doc;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.tags.Tag;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * 【E-03】OpenAPI 3 全局配置。
 *
 * <p>在原有最小配置（标题/版本/联系人）基础上补齐：全局 Bearer 安全方案、服务地址、
 * 4 个业务标签。安全方案与项目真实鉴权一致——Spring Security + JWT
 * （请求头 {@code Authorization: Bearer <token>}），<b>不使用 Sa-Token</b>，
 * 文档只声明认证方式，实际校验仍由 {@code SecurityConfig} 完成。</p>
 *
 * @author 企业智能知识库项目组
 */
@Configuration
public class OpenApiConfig {

    /** 安全方案名称，被 {@link SecurityRequirement} 与各分组复用 */
    public static final String SECURITY_SCHEME = "bearerAuth";

    /**
     * 构建全局 OpenAPI 元信息。
     *
     * @return OpenAPI 配置对象
     */
    @Bean
    public OpenAPI knowledgeBaseOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("企业私有知识库RAG Agent接口文档")
                        .description("""
                                企业智能知识库平台后端接口文档（自研 RAG 检索链路，不使用 LangChain4j / SpringAI）。

                                **能力范围**
                                - 知识库与文档管理、成员权限
                                - 分层检索缓存（Caffeine L1 + Redis L2）、失效广播、预热与报表
                                - RAG 检索（向量 + BM25 + RRF 融合 + 多策略重排）、检索历史/反馈/导出

                                **工程底座（E 系列）**
                                - E-01 统一错误码与全局异常治理：所有错误响应固定字段 code / message / detail / traceId / timestamp / path
                                - E-02 MDC 全链路 traceId：请求链路可透传 `X-Trace-Id`，异步/订阅/定时任务自动续接
                                - E-03 OpenAPI3 文档：本页

                                **鉴权说明**：除登录、健康检查外，全部接口需要 `Authorization: Bearer <token>`；
                                未登录返回 401，无权限返回 403，业务错误统一 HTTP 200 + 非 0 code（与存量约定一致）。
                                """)
                        .version("1.0.0")
                        .contact(new Contact()
                                .name("企业智能知识库项目组")
                                .url("https://github.com/ayeep9/enterprise-intelligent-knowledge-base"))
                        .license(new License().name("Internal Use Only")))
                .servers(List.of(new Server().url("http://localhost:8080").description("本地开发环境")))
                .components(new Components().addSecuritySchemes(SECURITY_SCHEME, new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")
                        .description("登录接口返回的 token，填入 `Bearer <token>`（Swagger UI 右上角 Authorize）")))
                .addSecurityItem(new SecurityRequirement().addList(SECURITY_SCHEME))
                .tags(List.of(
                        new Tag().name("kb-core").description("知识库与文档基础管理"),
                        new Tag().name("rag-cache").description("分层缓存、失效广播、预热任务与报表（P3 核心）"),
                        new Tag().name("rag-search").description("RAG 检索、向量查询、重排与检索质量"),
                        new Tag().name("admin").description("运维管理、清理任务、死信巡检与 RBAC")
                ));
    }
}
