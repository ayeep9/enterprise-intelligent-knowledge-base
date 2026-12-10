package com.enterprise.kb.document;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.document.config.DocSnapshotExportProperties;
import com.enterprise.kb.document.dto.DocSnapshotExportPlan;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.service.DocSnapshotExportService;
import com.enterprise.kb.document.service.DocSnapshotMarkdownRenderer;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.util.unit.DataSize;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-24】快照导出服务单元测试。
 *
 * <p>覆盖：markdown 元信息格式、**超大快照 UTF-8 安全截断与标注**、zip 结构（index.md + 每版本一个文件）、
 * 审计写入（含导出类型）、以及各类校验分支（快照不存在 / 文档不存在 / 跨库 / 无读权限 / 无版本可导）。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-24：文档快照导出服务")
@org.junit.jupiter.api.Tag("unit")
class DocSnapshotExportServiceTest {

    private static final long DOC_ID = 100L;

    private static final long KB_ID = 7L;

    private final KbDocSnapshotMapper snapshotMapper = mock(KbDocSnapshotMapper.class);

    private final KbDocumentMapper documentMapper = mock(KbDocumentMapper.class);

    private final KbMembershipService kbMembershipService = mock(KbMembershipService.class);

    private final OperationAuditService auditService = mock(OperationAuditService.class);

    private final DocSnapshotExportProperties properties = new DocSnapshotExportProperties();

    private DocSnapshotExportService service;

    /**
     * 纯 Mockito 单测没有 Spring / MyBatis 上下文，LambdaQueryWrapper 解析列名需要先注册 TableInfo。
     */
    @BeforeAll
    static void initMybatisPlusMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                KbDocSnapshot.class);
    }

    /** 服务层用 {@code SecurityUtils.getCurrentUserId()} 取当前用户，单测需要先放入登录态 */
    @org.junit.jupiter.api.BeforeEach
    void login() {
        com.enterprise.kb.common.security.LoginUser loginUser =
                new com.enterprise.kb.common.security.LoginUser(1L, "admin", null, "管理员", 1,
                        java.util.Set.of(), java.util.Set.of());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        loginUser, null, loginUser.getAuthorities()));
    }

    @org.junit.jupiter.api.AfterEach
    void logout() {
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }

    /**
     * 构造被测服务。
     *
     * @param maxSize 单快照导出上限
     * @return 服务实例
     */
    private DocSnapshotExportService service(long maxSize) {
        properties.setMaxSnapshotSize(DataSize.ofBytes(maxSize));
        service = new DocSnapshotExportService(snapshotMapper, documentMapper, kbMembershipService,
                new DocSnapshotMarkdownRenderer(properties), auditService, new ObjectMapper(), properties);
        return service;
    }

    /**
     * 构造快照实体。
     *
     * @param version 版本号
     * @param content 正文
     * @return 快照
     */
    private KbDocSnapshot snapshot(int version, String content) {
        KbDocSnapshot snapshot = new KbDocSnapshot();
        snapshot.setId(1000L + version);
        snapshot.setDocId(DOC_ID);
        snapshot.setKbId(KB_ID);
        snapshot.setVersion(version);
        snapshot.setDocTitle("制度手册.txt");
        snapshot.setDocContent(content);
        snapshot.setChunkCount(3);
        snapshot.setCreateBy("admin");
        snapshot.setCreateTime(LocalDateTime.of(2026, 10, 8, 10, 30, 0));
        snapshot.setRemark("更新标题");
        return snapshot;
    }

    private KbDocument document() {
        KbDocument document = new KbDocument();
        document.setId(DOC_ID);
        document.setKbId(KB_ID);
        document.setFileName("制度手册.txt");
        return document;
    }

    // ==================================================================
    // TC-E1：单快照 markdown
    // ==================================================================

    @Test
    @DisplayName("TC-E1：单快照导出为 markdown，头部含知识库/文档/版本/创建人/创建时间/切片数，正文完整")
    void shouldExportSingleSnapshotAsMarkdown() throws IOException {
        KbDocSnapshot snapshot = snapshot(3, "第一段正文\n第二段正文");
        when(snapshotMapper.selectById(1003L)).thenReturn(snapshot);
        when(documentMapper.selectById(DOC_ID)).thenReturn(document());
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        DocSnapshotExportPlan plan = service(DataSize.ofMegabytes(5).toBytes()).prepareSingleExport(1003L);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.writeSingleMarkdown(plan, out);
        String md = out.toString(StandardCharsets.UTF_8);

        assertThat(plan.fileName()).isEqualTo("doc-100-v3.md");
        assertThat(plan.contentType()).isEqualTo(DocSnapshotExportPlan.CONTENT_TYPE_MARKDOWN);
        assertThat(plan.snapshotCount()).isEqualTo(1);
        assertThat(md).startsWith("# 文档快照 v3");
        assertThat(md).contains("| 知识库ID | 7 |")
                .contains("| 文档ID | 100 |")
                .contains("| 版本号 | v3 |")
                .contains("| 创建人 | admin |")
                .contains("| 创建时间 | 2026-10-08 10:30:00 |")
                .contains("| 切片数量 | 3 |")
                .contains("| 是否截断 | 否 |");
        assertThat(md).contains("第一段正文\n第二段正文");
    }

    @Test
    @DisplayName("TC-E2：超过上限的正文按 UTF-8 边界截断，头部与末尾都标注已截断")
    void shouldTruncateOversizedSnapshot() throws IOException {
        // 1000 个汉字 = 3000 字节；上限设 1026 字节（配置有 1KB 下限保护）→ 只应导出 342 个汉字
        String content = "制".repeat(1000);
        when(snapshotMapper.selectById(1001L)).thenReturn(snapshot(1, content));
        when(documentMapper.selectById(DOC_ID)).thenReturn(document());
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        DocSnapshotExportPlan plan = service(1026L).prepareSingleExport(1001L);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.writeSingleMarkdown(plan, out);
        String md = out.toString(StandardCharsets.UTF_8);

        assertThat(md).contains("| 是否截断 | 是（" + DocSnapshotMarkdownRenderer.TRUNCATED_MARKER + "） |");
        assertThat(md).contains("| 正文体积 | 1026 / 3000 字节 |");
        assertThat(md).contains("原始正文 3000 字节");
        // 截断后正文部分不超过上限，且不出现半个汉字（UTF-8 解码成功即证明）
        int bodyStart = md.indexOf("\n---\n\n") + "\n---\n\n".length();
        int bodyEnd = md.indexOf("\n\n> ⚠ ");
        String body = md.substring(bodyStart, bodyEnd);
        assertThat(body.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1026);
        assertThat(body).isEqualTo("制".repeat(342));
    }

    // ==================================================================
    // TC-E3：zip 打包
    // ==================================================================

    @Test
    @DisplayName("TC-E3：打包导出包含 index.md 与每个版本一个 md，清单按版本倒序列出版本号/时间/摘要")
    void shouldExportZipWithIndex() throws IOException {
        when(documentMapper.selectById(DOC_ID)).thenReturn(document());
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);
        KbDocSnapshot v2 = snapshot(2, "第二版正文");
        KbDocSnapshot v1 = snapshot(1, "第一版正文");
        when(snapshotMapper.selectExportIndexRows(any(), anyInt())).thenReturn(List.of(v2, v1));
        when(snapshotMapper.selectCount(any())).thenReturn(2L);
        when(snapshotMapper.selectById(1002L)).thenReturn(v2);
        when(snapshotMapper.selectById(1001L)).thenReturn(v1);

        DocSnapshotExportPlan plan = service(DataSize.ofMegabytes(5).toBytes()).prepareZipExport(DOC_ID);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.writeZip(DOC_ID, out);

        assertThat(plan.fileName()).isEqualTo("doc-100-snapshots.zip");
        assertThat(plan.contentType()).isEqualTo(DocSnapshotExportPlan.CONTENT_TYPE_ZIP);

        java.util.Map<String, String> entries = readZip(out.toByteArray());
        assertThat(entries).containsOnlyKeys("index.md", "v1.md", "v2.md");
        assertThat(entries.get("index.md"))
                .contains("# 文档历史版本快照清单")
                .contains("| 知识库ID | 7 |")
                .contains("| 文档ID | 100 |")
                .contains("| 版本数量 | 2 |")
                .contains("| v2 | 2026-10-08 10:30:00 | admin | 3 | v2.md |")
                .contains("| v1 |");
        assertThat(entries.get("v2.md")).contains("# 文档快照 v2").contains("第二版正文");
        assertThat(entries.get("v1.md")).contains("# 文档快照 v1").contains("第一版正文");
    }

    @Test
    @DisplayName("TC-E3：文档没有任何版本时拒绝打包导出（30014）")
    void shouldRejectZipWhenNoSnapshot() {
        when(documentMapper.selectById(DOC_ID)).thenReturn(document());
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);
        when(snapshotMapper.selectCount(any())).thenReturn(0L);

        assertThatThrownBy(() -> service(1024L).prepareZipExport(DOC_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.DOC_SNAPSHOT_NOT_FOUND.getCode());
    }

    // ==================================================================
    // TC-E4：权限与归属校验
    // ==================================================================

    @Test
    @DisplayName("TC-E4：无知识库读权限 → 30002，且不写审计")
    void shouldRejectWithoutKbReadPermission() {
        when(snapshotMapper.selectById(1001L)).thenReturn(snapshot(1, "正文"));
        when(kbMembershipService.canRead(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> service(1024L).prepareSingleExport(1001L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.KB_ACCESS_DENIED.getCode());
        verify(auditService, never()).recordAsync(any());
    }

    @Test
    @DisplayName("TC-E4：快照不存在 → 30014；打包时文档不存在 → 30003")
    void shouldRejectMissingSnapshotOrDocument() {
        when(snapshotMapper.selectById(999L)).thenReturn(null);
        assertThatThrownBy(() -> service(1024L).prepareSingleExport(999L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.DOC_SNAPSHOT_NOT_FOUND.getCode());

        when(documentMapper.selectById(999L)).thenReturn(null);
        assertThatThrownBy(() -> service(1024L).prepareZipExport(999L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.DOCUMENT_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("TC-E4：快照与文档归属知识库不一致 → 拒绝导出（30003）")
    void shouldRejectCrossKnowledgeBase() {
        when(snapshotMapper.selectById(1001L)).thenReturn(snapshot(1, "正文"));
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);
        KbDocument other = document();
        other.setKbId(99L);
        when(documentMapper.selectById(DOC_ID)).thenReturn(other);

        assertThatThrownBy(() -> service(1024L).prepareSingleExport(1001L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不属于同一知识库");
    }

    @Test
    @DisplayName("TC-E4：文档已逻辑删除（查不到文档行）时仍允许导出历史版本")
    void shouldAllowExportWhenDocumentDeleted() throws IOException {
        when(snapshotMapper.selectById(1001L)).thenReturn(snapshot(1, "历史正文"));
        when(documentMapper.selectById(DOC_ID)).thenReturn(null);
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);

        DocSnapshotExportPlan plan = service(1024L).prepareSingleExport(1001L);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.writeSingleMarkdown(plan, out);

        assertThat(out.toString(StandardCharsets.UTF_8)).contains("历史正文");
    }

    // ==================================================================
    // TC-E5：审计
    // ==================================================================

    @Test
    @DisplayName("TC-E5：导出写 SNAPSHOT_EXPORT 审计（单快照/打包、快照ID/文档ID、上限）")
    void shouldWriteExportAudit() {
        when(snapshotMapper.selectById(1001L)).thenReturn(snapshot(1, "正文"));
        when(documentMapper.selectById(DOC_ID)).thenReturn(document());
        when(kbMembershipService.canRead(any(), any())).thenReturn(true);
        when(snapshotMapper.selectCount(any())).thenReturn(2L);

        DocSnapshotExportService svc = service(5L * 1024 * 1024);
        svc.prepareSingleExport(1001L);
        svc.prepareZipExport(DOC_ID);

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService, org.mockito.Mockito.times(2)).recordAsync(captor.capture());
        List<AuditRecordContext> contexts = captor.getAllValues();

        AuditRecordContext single = contexts.get(0);
        assertThat(single.getAction()).isEqualTo("SNAPSHOT_EXPORT");
        assertThat(single.getModule()).isEqualTo("DOCUMENT");
        assertThat(single.getKbId()).isEqualTo(KB_ID);
        assertThat(single.getDocId()).isEqualTo(DOC_ID);
        assertThat(single.getTargetId()).isEqualTo(1001L);
        assertThat(single.getAfterSnapshot())
                .contains("\"exportType\":\"SINGLE\"")
                .contains("\"snapshotId\":\"1001\"")
                .contains("maxSnapshotSizeBytes");

        AuditRecordContext zip = contexts.get(1);
        assertThat(zip.getAfterSnapshot())
                .contains("\"exportType\":\"ZIP\"")
                .contains("\"snapshotCount\":2")
                .contains("\"snapshotId\":\"\"");
    }

    /**
     * 读取 zip 字节为"条目名 → 文本内容"。
     *
     * @param bytes zip 字节
     * @return 条目映射
     * @throws IOException 解析失败
     */
    private java.util.Map<String, String> readZip(byte[] bytes) throws IOException {
        java.util.Map<String, String> entries = new java.util.LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                names.add(entry.getName());
                entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(names).as("zip 内条目顺序：清单在前").startsWith("index.md");
        return entries;
    }
}
