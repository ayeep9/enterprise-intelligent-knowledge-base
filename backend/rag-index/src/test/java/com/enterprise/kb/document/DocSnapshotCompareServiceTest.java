package com.enterprise.kb.document;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.document.config.DocSnapshotCompareProperties;
import com.enterprise.kb.document.dto.DiffSegment;
import com.enterprise.kb.document.dto.DocSnapshotCompareResponse;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.document.service.DocSnapshotCompareService;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-25】快照版本对比服务单元测试。
 *
 * <p>覆盖：段落级 diff 的三种标记、跨文档/不存在/同版本校验、**超长截断保护**、
 * 知识库读权限拦截与审计落库。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-25：文档快照版本对比服务")
@org.junit.jupiter.api.Tag("unit")
class DocSnapshotCompareServiceTest {

    private static final long DOC_ID = 100L;

    private static final long KB_ID = 7L;

    private final KbDocSnapshotMapper snapshotMapper = mock(KbDocSnapshotMapper.class);

    private final KbMembershipService kbMembershipService = mock(KbMembershipService.class);

    private final OperationAuditService auditService = mock(OperationAuditService.class);

    private final DocSnapshotCompareProperties properties = new DocSnapshotCompareProperties();

    private DocSnapshotCompareService service;

    @BeforeEach
    void login() {
        com.enterprise.kb.common.security.LoginUser loginUser =
                new com.enterprise.kb.common.security.LoginUser(1L, "admin", null, "管理员", 1,
                        java.util.Set.of(), java.util.Set.of());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        loginUser, null, loginUser.getAuthorities()));
    }

    @AfterEach
    void logout() {
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }

    /**
     * 构造被测服务。
     *
     * @param maxLength 单侧最大字符数
     * @return 服务实例
     */
    private DocSnapshotCompareService service(int maxLength) {
        properties.setMaxLength(maxLength);
        service = new DocSnapshotCompareService(snapshotMapper, kbMembershipService, properties,
                auditService, new ObjectMapper());
        return service;
    }

    /**
     * 构造快照实体。
     *
     * @param id      快照ID
     * @param version 版本号
     * @param docId   文档ID
     * @param content 正文
     * @return 快照
     */
    private KbDocSnapshot snapshot(long id, int version, long docId, String content) {
        KbDocSnapshot snapshot = new KbDocSnapshot();
        snapshot.setId(id);
        snapshot.setDocId(docId);
        snapshot.setKbId(KB_ID);
        snapshot.setVersion(version);
        snapshot.setDocTitle("制度手册.txt");
        snapshot.setDocContent(content);
        snapshot.setChunkCount(2);
        snapshot.setCreateBy("admin");
        snapshot.setCreateTime(LocalDateTime.of(2026, 10, 9, 10, 0));
        snapshot.setRemark("更新内容");
        return snapshot;
    }

    /**
     * 取某类型的段落文本。
     *
     * @param response 对比结果
     * @param type     类型
     * @return 文本列表
     */
    private List<String> textsOf(DocSnapshotCompareResponse response, String type) {
        return response.getSegments().stream()
                .filter(segment -> type.equals(segment.getType()))
                .map(DiffSegment::getText)
                .toList();
    }

    // ==================================================================
    // TC-C1：同文档对比与标记
    // ==================================================================

    @Test
    @DisplayName("TC-C1：同文档两版本对比——新增/删除/不变段落标记正确")
    void shouldDiffSameDocument() {
        KbDocSnapshot left = snapshot(1L, 1, DOC_ID, "第一段\n第二段\n第三段");
        KbDocSnapshot right = snapshot(2L, 2, DOC_ID, "第一段\n第二段改\n第三段\n第四段");
        when(snapshotMapper.selectById(1L)).thenReturn(left);
        when(snapshotMapper.selectById(2L)).thenReturn(right);
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        DocSnapshotCompareResponse response = service(10000).compare(DOC_ID, 1L, 2L);

        assertThat(response.getDocId()).isEqualTo(DOC_ID);
        assertThat(response.getKbId()).isEqualTo(KB_ID);
        assertThat(response.getLeft().getVersion()).isEqualTo(1);
        assertThat(response.getRight().getVersion()).isEqualTo(2);
        assertThat(response.isTruncated()).isFalse();
        assertThat(response.getMessage()).isNull();
        // 不变的段落（第一段/第三段）与两侧各自独有/改动的段落
        assertThat(textsOf(response, DiffSegment.TYPE_UNCHANGED)).contains("第一段", "第三段");
        assertThat(textsOf(response, DiffSegment.TYPE_REMOVED)).contains("第二段");
        assertThat(textsOf(response, DiffSegment.TYPE_ADDED)).anyMatch(text -> text.contains("第二段改"));
        assertThat(textsOf(response, DiffSegment.TYPE_ADDED)).contains("第四段");
        assertThat(response.getUnchangedCount()).isEqualTo(textsOf(response, DiffSegment.TYPE_UNCHANGED).size());
        assertThat(response.getTotalChars())
                .isEqualTo(left.getDocContent().length() + right.getDocContent().length());
    }

    @Test
    @DisplayName("TC-C1：内容完全一致时只有一个 unchanged 分段")
    void shouldReportAllUnchanged() {
        when(snapshotMapper.selectById(1L)).thenReturn(snapshot(1L, 1, DOC_ID, "第一段\n第二段"));
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 2, DOC_ID, "第一段\n第二段"));
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        DocSnapshotCompareResponse response = service(10000).compare(DOC_ID, 1L, 2L);

        assertThat(response.getSegments()).hasSize(1);
        assertThat(response.getSegments().get(0).getType()).isEqualTo(DiffSegment.TYPE_UNCHANGED);
        assertThat(response.getSegments().get(0).getText()).isEqualTo("第一段\n第二段");
        assertThat(response.getAddedCount()).isZero();
        assertThat(response.getRemovedCount()).isZero();
    }

    @Test
    @DisplayName("TC-C1：空正文对比不报错（两侧都没有段落）")
    void shouldHandleEmptyContent() {
        when(snapshotMapper.selectById(1L)).thenReturn(snapshot(1L, 1, DOC_ID, null));
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 2, DOC_ID, "   "));
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        DocSnapshotCompareResponse response = service(10000).compare(DOC_ID, 1L, 2L);

        assertThat(response.getSegments()).isEmpty();
        // 字符数按原始文本计（右侧是 3 个空格），但没有任何有效段落
        assertThat(response.getTotalChars()).isEqualTo(3);
    }

    // ==================================================================
    // TC-C2：校验
    // ==================================================================

    @Test
    @DisplayName("TC-C2：跨文档对比 → 30003（不允许把两个文档的版本拼在一起）")
    void shouldRejectCrossDocument() {
        when(snapshotMapper.selectById(1L)).thenReturn(snapshot(1L, 1, DOC_ID, "正文"));
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 2, 999L, "正文"));

        assertThatThrownBy(() -> service(10000).compare(DOC_ID, 1L, 2L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不属于同一文档");
        verify(auditService, never()).recordAsync(any());
    }

    @Test
    @DisplayName("TC-C2：快照不存在 → 30014；同一快照对比 → 10001")
    void shouldRejectMissingOrSameSnapshot() {
        when(snapshotMapper.selectById(1L)).thenReturn(null);
        assertThatThrownBy(() -> service(10000).compare(DOC_ID, 1L, 2L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.DOC_SNAPSHOT_NOT_FOUND.getCode());

        assertThatThrownBy(() -> service(10000).compare(DOC_ID, 5L, 5L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("两个不同的版本");
    }

    @Test
    @DisplayName("TC-C2：无知识库读权限 → 30002，且不写审计")
    void shouldRejectWithoutReadPermission() {
        when(snapshotMapper.selectById(1L)).thenReturn(snapshot(1L, 1, DOC_ID, "正文"));
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 2, DOC_ID, "正文"));
        when(kbMembershipService.canRead(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> service(10000).compare(DOC_ID, 1L, 2L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.KB_ACCESS_DENIED.getCode());
        verify(auditService, never()).recordAsync(any());
    }

    // ==================================================================
    // TC-C3：超长截断
    // ==================================================================

    @Test
    @DisplayName("TC-C3：单侧超过 max-length 时按字符截断，返回 truncated=true 与提示，并记录原始字符数")
    void shouldTruncateLongContent() {
        String longLeft = "行".repeat(500);
        String longRight = "行".repeat(300) + "新增";
        when(snapshotMapper.selectById(1L)).thenReturn(snapshot(1L, 1, DOC_ID, longLeft));
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 2, DOC_ID, longRight));
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        DocSnapshotCompareResponse response = service(200).compare(DOC_ID, 1L, 2L);

        assertThat(response.isTruncated()).isTrue();
        assertThat(response.getLeft().isTruncated()).isTrue();
        assertThat(response.getLeft().getCharCount()).isEqualTo(200);
        assertThat(response.getLeft().getOriginalCharCount()).isEqualTo(500);
        // 右侧 302 字符同样超过 200 上限，也应被截断（截断判定是"逐侧"的）
        assertThat(response.getRight().isTruncated()).isTrue();
        assertThat(response.getRight().getCharCount()).isEqualTo(200);
        assertThat(response.getRight().getOriginalCharCount()).isEqualTo(302);
        assertThat(response.getTotalChars()).isEqualTo(400);
        assertThat(response.getMessage()).contains("内容已截断").contains("导出");
    }

    @Test
    @DisplayName("TC-C3：max-length 配置小于 100 时按 100 生效（防呆，避免对比结果永远为空）")
    void shouldClampMaxLength() {
        properties.setMaxLength(0);
        assertThat(properties.effectiveMaxLength()).isEqualTo(100);
        properties.setMaxLength(-5);
        assertThat(properties.effectiveMaxLength()).isEqualTo(100);
        properties.setMaxLength(10000);
        assertThat(properties.effectiveMaxLength()).isEqualTo(10000);
    }

    // ==================================================================
    // TC-C4：审计
    // ==================================================================

    @Test
    @DisplayName("TC-C4：对比写 SNAPSHOT_COMPARE 审计（文档ID + 两个快照ID + 版本号 + 截断标记）")
    void shouldWriteCompareAudit() {
        when(snapshotMapper.selectById(1L)).thenReturn(snapshot(1L, 1, DOC_ID, "第一段"));
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 2, DOC_ID, "第一段\n第二段"));
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        service(10000).compare(DOC_ID, 1L, 2L);

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordAsync(captor.capture());
        AuditRecordContext context = captor.getValue();
        assertThat(context.getAction()).isEqualTo("SNAPSHOT_COMPARE");
        assertThat(context.getModule()).isEqualTo("DOCUMENT");
        assertThat(context.getDocId()).isEqualTo(DOC_ID);
        assertThat(context.getKbId()).isEqualTo(KB_ID);
        assertThat(context.getTargetId()).isEqualTo(DOC_ID);
        assertThat(context.getAfterSnapshot())
                .contains("\"leftSnapshotId\":\"1\"")
                .contains("\"rightSnapshotId\":\"2\"")
                .contains("\"leftVersion\":1")
                .contains("\"rightVersion\":2")
                .contains("\"truncated\":false");
    }
}
