package com.enterprise.kb.rag.controller;

import com.enterprise.kb.rag.dto.RagQueryExportSubmitRequest;
import com.enterprise.kb.rag.service.RagQueryExportService;
import jakarta.validation.Valid;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P6-02/D4】检索历史导出接口的请求体绑定测试。
 *
 * <p>缺陷现场：{@code POST /api/rag/query-export/export} 的方法参数缺 {@code @RequestBody}，
 * Spring MVC 于是按"请求参数绑定"处理，前端 POST 的 JSON 过滤体被<b>静默丢弃</b>，
 * 导出结果永远是全量。不报错、日志无异常，属于最难自查的一类缺陷。</p>
 *
 * <p>因此这里做两层验证：</p>
 * <ol>
 *   <li>注解契约：{@code export} 的参数必须同时带 {@code @RequestBody} 与 {@code @Valid}，
 *       且 {@code required=false}（空体=全量导出，不返 400）；</li>
 *   <li>真实绑定：用 standalone MockMvc 发一段 JSON，断言 Service 收到的
 *       {@link RagQueryExportSubmitRequest} 里过滤条件确实被填充——只测注解会被
 *       "注解在、但参数类型不匹配"骗过，真实发一次请求才算数。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02/D4 导出接口请求体绑定")
class RagQueryExportControllerBindingTest {

    @Test
    @DisplayName("TC-D4-01 export 参数标注 @RequestBody(required=false) + @Valid")
    void exportParameterIsAnnotated() {
        Parameter parameter = exportParameter();

        RequestBody requestBody = parameter.getAnnotation(RequestBody.class);
        assertThat(requestBody).as("缺 @RequestBody 会导致 JSON 过滤条件被静默丢弃").isNotNull();
        assertThat(requestBody.required()).as("空条件应走全量导出，而不是 400").isFalse();
        assertThat(parameter.getAnnotation(Valid.class)).as("导出条件需要参数校验").isNotNull();
        assertThat(parameter.getType()).isEqualTo(RagQueryExportSubmitRequest.class);
    }

    @Test
    @DisplayName("TC-D4-02 POST JSON 过滤条件被完整绑定到 Service 入参")
    void jsonFiltersReachService() throws Exception {
        RagQueryExportService service = mock(RagQueryExportService.class);
        when(service.submitExport(any())).thenReturn(null);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new RagQueryExportController(service)).build();

        mockMvc.perform(post("/api/rag/query-export/export")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kbIds\":[11,22],\"feedbackType\":\"like\",\"slowOnly\":true,\"userId\":7}"))
                .andExpect(status().isOk());

        ArgumentCaptor<RagQueryExportSubmitRequest> captor =
                ArgumentCaptor.forClass(RagQueryExportSubmitRequest.class);
        verify(service).submitExport(captor.capture());
        RagQueryExportSubmitRequest request = captor.getValue();
        assertThat(request).as("请求体没有被绑定，Service 收到 null").isNotNull();
        assertThat(request.getKbIds()).containsExactly(11L, 22L);
        assertThat(request.getFeedbackType()).isEqualTo("like");
        assertThat(request.getSlowOnly()).isTrue();
        assertThat(request.getUserId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("TC-D4-03 空请求体按全量导出处理（Service 收到 null，不报 400）")
    void emptyBodyFallsBackToFullExport() throws Exception {
        RagQueryExportService service = mock(RagQueryExportService.class);
        when(service.submitExport(any())).thenReturn(null);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new RagQueryExportController(service)).build();

        mockMvc.perform(post("/api/rag/query-export/export"))
                .andExpect(status().isOk());

        verify(service).submitExport(null);
    }

    @Test
    @DisplayName("TC-D4-04 分页接口保持 GET 参数绑定语义（不能被顺手改成 @RequestBody）")
    void pageKeepsQueryBinding() {
        Method page = Arrays.stream(RagQueryExportController.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("page"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到 page 方法"));

        assertThat(page.getAnnotation(PostMapping.class)).as("分页是 GET 查询").isNull();
        for (Parameter parameter : page.getParameters()) {
            assertThat(parameter.getAnnotation(RequestBody.class))
                    .as("GET 分页用查询参数绑定，不应有 @RequestBody")
                    .isNull();
        }
    }

    /**
     * 取导出接口的请求体参数。
     *
     * @return 方法参数
     */
    private Parameter exportParameter() {
        Method export = Arrays.stream(RagQueryExportController.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("export"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到 export 方法"));
        List<Parameter> parameters = Arrays.asList(export.getParameters());
        assertThat(parameters).hasSize(1);
        return parameters.get(0);
    }
}
