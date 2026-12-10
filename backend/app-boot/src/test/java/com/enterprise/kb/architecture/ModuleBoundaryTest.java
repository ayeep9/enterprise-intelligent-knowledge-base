package com.enterprise.kb.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Repository;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.RestController;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 领域模块边界约束（可执行架构测试）。
 *
 * <p>项目采用"单体 + 领域模块化包"结构，包边界是口头约定的话迟早会腐化。
 * 这里把约定变成会失败的测试，任何一次分层违规都会在 {@code mvn test} 阶段暴露。</p>
 *
 * <p>规则刻意保持克制（只约束真正重要的依赖方向），
 * 过于严苛的架构规则会逼着开发者绕过它，反而失去意义。</p>
 *
 * @author 企业智能知识库项目组
 */
@AnalyzeClasses(packages = "com.enterprise.kb",
        importOptions = {ImportOption.DoNotIncludeTests.class, ImportOption.DoNotIncludeJars.class})
@org.junit.jupiter.api.Tag("unit")
class ModuleBoundaryTest {

    /** 实体包后缀 */
    private static final String ENTITY_PACKAGE = "..entity..";

    /** Mapper 包后缀 */
    private static final String MAPPER_PACKAGE = "..mapper..";

    @ArchTest
    static final ArchRule 实体不应依赖服务与接口层 =
            noClasses().that().resideInAPackage(ENTITY_PACKAGE)
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..service..", "..controller..", "..mapper..", "..dto..")
                    .because("实体只描述数据本身，不能反向依赖上层；否则持久层会被业务逻辑污染");

    @ArchTest
    static final ArchRule Mapper不应依赖服务与接口层 =
            noClasses().that().resideInAPackage(MAPPER_PACKAGE)
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..service..", "..controller..")
                    .because("Mapper 位于最底层，只能被上层调用，不能反向调用");

    @ArchTest
    static final ArchRule 接口层不应直接依赖Mapper =
            noClasses().that().areAnnotatedWith(RestController.class)
                    .or().areAnnotatedWith(Controller.class)
                    .should().dependOnClassesThat().resideInAPackage(MAPPER_PACKAGE)
                    .because("Controller 必须经过 Service，直接调 Mapper 会绕过权限校验与业务规则");

    @ArchTest
    static final ArchRule 通用包不应依赖业务领域包 =
            noClasses().that().resideInAPackage("..common..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..rbac..", "..document..", "..knowledgebase..", "..auth..", "..system..")
                    .because("common 是被所有领域复用的底座，一旦依赖具体领域就会形成反向耦合");

    @ArchTest
    static final ArchRule Service应位于service包内 =
            classes().that().areAnnotatedWith(Service.class)
                    .should().resideInAPackage("..service..")
                    .because("服务实现统一放 service 包，便于定位与包边界校验");

    @ArchTest
    static final ArchRule Mapper应以Mapper结尾并位于mapper包内 =
            classes().that().areAnnotatedWith(Repository.class)
                    .or().haveSimpleNameEndingWith("Mapper")
                    .should().resideInAPackage("..mapper..")
                    .because("数据访问对象统一放 mapper 包");

    @ArchTest
    static final ArchRule Agent工具不应直连向量存储 =
            noClasses().that().resideInAPackage("..agent.tool..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..vector.store..", "..vector.embedding..")
                    .because("Agent 工具必须经由 RetrievalService / HybridRetriever 访问向量能力，"
                            + "否则权限下推、正文回表、陈旧向量丢弃这些关键逻辑都会被绕过");

    @ArchTest
    static final ArchRule 检索与Agent核心不应反向依赖阶段8横切能力 =
            noClasses().that().resideInAnyPackage("..agent..", "..rag..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..chat..", "..cache..", "..ratelimit..")
                    .because("依赖方向必须是 chat → agent/rag，缓存与限流通过装饰器与拦截器生效；"
                            + "反向依赖一旦出现，核心链路就会被迫感知会话与限流，"
                            + "日后想换掉 Redis 或限流算法就得动核心代码");
}
