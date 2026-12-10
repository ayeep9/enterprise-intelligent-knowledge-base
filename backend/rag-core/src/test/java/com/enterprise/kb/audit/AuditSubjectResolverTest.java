package com.enterprise.kb.audit;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.audit.support.AuditSubjectResolver;
import com.enterprise.kb.audit.support.AuditSubjectResolver.AuditSubject;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.document.dto.DocumentResponse;
import com.enterprise.kb.document.dto.UploadCheckRequest;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.vector.dto.ManualRetryResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P2-20】审计业务维度（kbId / docId）自动提取单元测试。
 *
 * <p>覆盖提取优先级链：<b>入参显式字段 → 返回值显式字段 → 请求参数/路径变量/URI 前缀 →
 * snapshotType + targetId 兜底 → 按文档反查知识库</b>，以及三条不变量：</p>
 * <ol>
 *     <li>提取失败不影响调用方（不抛异常、返回已提取到的部分）；</li>
 *     <li>流式返回值不反射取属性（避免消费输入流，P2-17 的教训）；</li>
 *     <li>拿不到就留 NULL，不猜业务归属。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-20：审计业务维度自动提取")
@org.junit.jupiter.api.Tag("unit")
class AuditSubjectResolverTest {

    private final KbDocumentMapper documentMapper = mock(KbDocumentMapper.class);

    private final AuditSubjectResolver resolver = new AuditSubjectResolver(documentMapper);

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    // ==================================================================
    // TC-S1：入参 / 返回值显式字段
    // ==================================================================

    @Test
    @DisplayName("TC-S1：入参 DTO 的 kbId 被提取（上传检查接口场景）")
    void shouldExtractKbIdFromRequestArgument() {
        UploadCheckRequest request = new UploadCheckRequest();
        request.setKbId(1001L);
        request.setFileName("制度.txt");

        AuditSubject subject = resolver.resolve(annotation("NONE"), new Object[]{request}, null, null);

        assertThat(subject.kbId()).isEqualTo(1001L);
        assertThat(subject.docId()).isNull();
    }

    @Test
    @DisplayName("TC-S1：返回值 DocumentResponse 的 id 视为 docId、kbId 直接取用（新建文档场景）")
    void shouldExtractFromDocumentResponse() {
        DocumentResponse response = DocumentResponse.builder()
                .id(2002L).kbId(1001L).fileName("制度.txt").build();

        // 同时验证 Result.data 拆包
        AuditSubject subject = resolver.resolve(annotation("DOCUMENT"), new Object[]{1001L},
                Result.ok(response), 1001L);

        assertThat(subject.docId()).as("DocumentResponse.id 应被推断为文档ID").isEqualTo(2002L);
        assertThat(subject.kbId()).as("返回值里的 kbId 应被采用").isEqualTo(1001L);
    }

    @Test
    @DisplayName("TC-S1：返回值仅含 docId（死信人工重试场景）时，kbId 由文档反查补齐")
    void shouldLookupKbIdByDocumentWhenOnlyDocIdPresent() {
        KbDocument document = new KbDocument();
        document.setId(3003L);
        document.setKbId(1001L);
        when(documentMapper.selectById(3003L)).thenReturn(document);

        ManualRetryResult result = ManualRetryResult.builder().id(9L).docId(3003L).message("ok").build();

        AuditSubject subject = resolver.resolve(annotation("NONE"), new Object[]{9L}, Result.ok(result), null);

        assertThat(subject.docId()).isEqualTo(3003L);
        assertThat(subject.kbId()).as("应由 docId 反查得到知识库ID").isEqualTo(1001L);
    }

    @Test
    @DisplayName("TC-S1：文档已逻辑删除时仍能反查到知识库（删除动作的审计也要落到知识库维度）")
    void shouldLookupDeletedDocument() {
        KbDocument deleted = new KbDocument();
        deleted.setId(4004L);
        deleted.setKbId(1001L);
        when(documentMapper.selectById(4004L)).thenReturn(null);
        when(documentMapper.selectDeletedById(4004L)).thenReturn(deleted);

        AuditSubject subject = resolver.resolve(annotation("DOCUMENT"), new Object[]{4004L}, null, 4004L);

        assertThat(subject.kbId()).isEqualTo(1001L);
        assertThat(subject.docId()).isEqualTo(4004L);
    }

    // ==================================================================
    // TC-S2：HTTP 请求参数 / 路径变量 / URI 前缀
    // ==================================================================

    @Test
    @DisplayName("TC-S2：请求参数名 kbId / docId 优先被采用（文件直传场景）")
    void shouldExtractFromRequestParameters() {
        bindRequest("POST", "/api/documents/upload/simple", Map.of(), Map.of("kbId", "1001"));

        AuditSubject subject = resolver.resolve(annotation("DOCUMENT"), new Object[]{1001L}, null, null);

        assertThat(subject.kbId()).isEqualTo(1001L);
    }

    @Test
    @DisplayName("TC-S2：路径变量 id 按 URI 前缀归属——/api/documents/{id} 记为文档")
    void shouldTreatDocumentUriPathVariableAsDocId() {
        bindRequest("DELETE", "/api/documents/5005", Map.of("id", "5005"), Map.of());

        AuditSubject subject = resolver.resolve(annotation("DOCUMENT"), new Object[]{5005L}, null, null);

        assertThat(subject.docId()).isEqualTo(5005L);
    }

    @Test
    @DisplayName("TC-S2：路径变量 id 按 URI 前缀归属——/api/knowledge-bases/{id} 记为知识库")
    void shouldTreatKnowledgeBaseUriPathVariableAsKbId() {
        bindRequest("DELETE", "/api/knowledge-bases/6006", Map.of("id", "6006"), Map.of());

        AuditSubject subject = resolver.resolve(annotation("KB"), new Object[]{6006L}, null, null);

        assertThat(subject.kbId()).isEqualTo(6006L);
        assertThat(subject.docId()).isNull();
    }

    @Test
    @DisplayName("TC-S2：命名路径变量（kbId）优先于 URI 前缀推断")
    void shouldPreferNamedPathVariable() {
        bindRequest("POST", "/api/kb/count/recalc/1001", Map.of("kbId", "1001"), Map.of());

        AuditSubject subject = resolver.resolve(annotation("NONE"), new Object[]{1001L}, null, null);

        assertThat(subject.kbId()).isEqualTo(1001L);
    }

    // ==================================================================
    // TC-S3：snapshotType + targetId 兜底
    // ==================================================================

    @Test
    @DisplayName("TC-S3：无任何显式信息时按 snapshotType 兜底（KB → kbId，DOCUMENT → docId）")
    void shouldFallbackBySnapshotType() {
        AuditSubject kb = resolver.resolve(annotation("KB"), new Object[0], null, 7007L);
        assertThat(kb.kbId()).isEqualTo(7007L);
        assertThat(kb.docId()).isNull();

        AuditSubject doc = resolver.resolve(annotation("DOCUMENT"), new Object[0], null, 8008L);
        assertThat(doc.docId()).isEqualTo(8008L);
    }

    @Test
    @DisplayName("TC-S3：snapshotType=NONE 且无显式信息时两项均为 NULL（不猜业务归属）")
    void shouldLeaveNullWhenNothingToExtract() {
        bindRequest("POST", "/api/vector/dead-letters/12/retry", Map.of("id", "12"), Map.of());

        AuditSubject subject = resolver.resolve(annotation("NONE"), new Object[]{12L}, null, 12L);

        assertThat(subject.isEmpty()).as("死信重试的入参是死信ID，不应被当成文档/知识库").isTrue();
    }

    @Test
    @DisplayName("TC-S3：两个ID均已提取时不会被后续步骤覆盖")
    void shouldKeepExplicitValuesOverFallback() {
        UploadCheckRequest request = new UploadCheckRequest();
        request.setKbId(1001L);

        AuditSubject subject = resolver.resolve(annotation("DOCUMENT"), new Object[]{request},
                DocumentResponse.builder().id(2002L).kbId(9999L).build(), 8888L);

        assertThat(subject.kbId()).as("入参显式 kbId 优先于返回值").isEqualTo(1001L);
        assertThat(subject.docId()).isEqualTo(2002L);
    }

    // ==================================================================
    // TC-S4：健壮性（绝不抛异常 / 绝不读流）
    // ==================================================================

    @Test
    @DisplayName("TC-S4：提取过程异常（反查数据库失败）不影响调用方，返回已提取到的部分")
    void shouldNotThrowWhenLookupFails() {
        when(documentMapper.selectById(anyLong())).thenThrow(new IllegalStateException("数据库不可用"));

        AuditSubject subject = resolver.resolve(annotation("DOCUMENT"), new Object[]{4004L}, null, 4004L);

        assertThat(subject.docId()).as("已提取到的 docId 仍应保留").isEqualTo(4004L);
        assertThat(subject.kbId()).isNull();
    }

    @Test
    @DisplayName("TC-S4：流式返回值不反射取属性（流未被消费，仍可完整读出）")
    void shouldNotTouchStreamingResult() throws Exception {
        String content = "下载内容";
        InputStreamResource resource = new InputStreamResource(
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        ResponseEntity<InputStreamResource> response = ResponseEntity.ok(resource);

        AuditSubject subject = resolver.resolve(annotation("DOCUMENT"), new Object[]{5005L}, response, 5005L);

        assertThat(subject.docId()).as("docId 来自 targetId/路径，不依赖读取响应体").isEqualTo(5005L);
        assertThat(new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .as("审计维度提取不得消费响应流（P2-17 的教训）")
                .isEqualTo(content);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 构造注解替身。
     *
     * @param snapshotType 快照类型
     * @return 注解替身
     */
    private AuditLog annotation(String snapshotType) {
        AuditLog auditLog = mock(AuditLog.class);
        when(auditLog.snapshotType()).thenReturn(snapshotType);
        return auditLog;
    }

    /**
     * 绑定当前线程的 Mock 请求（模拟 MVC 上下文）。
     *
     * @param method      HTTP 方法
     * @param uri         请求路径
     * @param pathVars    路径变量
     * @param params      请求参数
     */
    private void bindRequest(String method, String uri, Map<String, String> pathVars, Map<String, String> params) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        if (!pathVars.isEmpty()) {
            request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, pathVars);
        }
        params.forEach(request::addParameter);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
}
