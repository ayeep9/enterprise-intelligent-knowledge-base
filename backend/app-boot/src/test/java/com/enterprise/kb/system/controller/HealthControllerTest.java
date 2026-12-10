package com.enterprise.kb.system.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 健康检查接口集成测试。
 *
 * <p>覆盖三条链路：正常返回、参数校验失败、路径不存在。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class HealthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("GET /api/health/ping 应返回成功码与 UP 状态")
    void pingShouldReturnSuccess() throws Exception {
        mockMvc.perform(get("/api/health/ping"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Trace-Id"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("成功"))
                .andExpect(jsonPath("$.data.status").value("UP"))
                .andExpect(jsonPath("$.data.application").value("enterprise-knowledge-base"))
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                // 回归测试：isSuccess() 不得被 Jackson 序列化为 success 字段（见评审缺陷 D-2）
                .andExpect(jsonPath("$.success").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/health/echo 传参时应原样回显")
    void echoShouldReturnMessage() throws Exception {
        mockMvc.perform(get("/api/health/echo").param("message", "检索增强生成"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("回显成功"))
                .andExpect(jsonPath("$.data.echo").value("检索增强生成"))
                .andExpect(jsonPath("$.data.length").value(6));
    }

    @Test
    @DisplayName("GET /api/health/echo 参数为空白时应返回 10001 参数错误")
    void echoWithBlankMessageShouldFail() throws Exception {
        mockMvc.perform(get("/api/health/echo").param("message", "   "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value("message 不能为空"));
    }

    @Test
    @DisplayName("GET /api/health/echo 缺少必填参数时应返回 10001 而非系统错误")
    void echoWithoutParamShouldReturnParamError() throws Exception {
        mockMvc.perform(get("/api/health/echo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value("缺少必填参数：message"));
    }

    @Test
    @DisplayName("匿名访问不存在的 /api 路径应返回 20001（不向未认证方暴露路径是否存在）")
    void unknownApiPathAnonymousShouldReturnUnauthorized() throws Exception {
        mockMvc.perform(get("/api/not-exist-path"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("已认证访问不存在的 /api 路径应返回 10003 资源不存在")
    @WithMockUser(username = "admin")
    void unknownApiPathAuthenticatedShouldReturnNotFound() throws Exception {
        mockMvc.perform(get("/api/not-exist-path"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10003));
    }

    @Test
    @DisplayName("默认全拒：不在白名单内的路径（含不存在的路径）匿名访问均返回 20001")
    void nonPublicPathShouldRequireAuthentication() throws Exception {
        // 安全策略是"默认拒绝、白名单放行"，未知路径不会被特殊对待，
        // 这样未认证调用方也无法通过 10003 探测服务器上有哪些路径存在
        mockMvc.perform(get("/not-exist-page.html"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20001));
    }
}
