package com.enterprise.kb;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 应用上下文加载测试。
 *
 * <p>作用：保证 Spring 容器能正常启动、所有 Bean 定义无冲突，
 * 是每个阶段提交前的最低门槛校验。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
class KnowledgeBaseApplicationTests {

    @Test
    @DisplayName("Spring 上下文应能正常加载")
    void contextLoads() {
        // 上下文加载失败会直接抛出异常，无需额外断言
    }
}
