package com.enterprise.kb.document;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.document.config.DocSnapshotCleanProperties;
import com.enterprise.kb.document.dto.DocSnapshotRestoreResponse;
import com.enterprise.kb.document.dto.DocSnapshotSummaryResponse;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.service.DocSnapshotPolicyResolver;
import com.enterprise.kb.document.service.DocSnapshotService;
import com.enterprise.kb.document.service.DocumentTextStore;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-21】快照服务单元测试（Mockito 替身）。
 *
 * <p>重点覆盖集成测试不容易构造的路径：<b>版本号冲突重试</b>、
 * <b>快照生成失败不阻断主流程</b>、<b>回滚幂等</b>与各类校验分支。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-21：文档版本快照服务")
@org.junit.jupiter.api.Tag("unit")
class DocSnapshotServiceTest {

    private final KbDocSnapshotMapper snapshotMapper = mock(KbDocSnapshotMapper.class);

    private final KbDocumentMapper documentMapper = mock(KbDocumentMapper.class);

    private final KbChunkMapper chunkMapper = mock(KbChunkMapper.class);

    private final KbMembershipService membershipService = mock(KbMembershipService.class);

    private final KnowledgeBaseMapper knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);

    private final OperationAuditService auditService = mock(OperationAuditService.class);

    private final DocumentTextStore textStore = new DocumentTextStore(chunkMapper);

    /** 【P2-22/P2-23】清理配置（全局兜底）与策略解析器（真实实现 + 替身 Mapper） */
    private final DocSnapshotCleanProperties cleanProperties = new DocSnapshotCleanProperties();

    private final DocSnapshotPolicyResolver policyResolver =
            new DocSnapshotPolicyResolver(knowledgeBaseMapper, cleanProperties);

    private final DocSnapshotService service =
            new DocSnapshotService(snapshotMapper, documentMapper, textStore, membershipService,
                    cleanProperties, policyResolver, auditService, new ObjectMapper());

    @BeforeEach
    void login() {
        LoginUser loginUser = new LoginUser(1L, "admin", null, "管理员", 1, Set.of(), Set.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    /**
     * 纯 Mockito 单测没有 Spring / MyBatis 上下文，{@code LambdaQueryWrapper} 解析列名需要先注册实体的
     * {@code TableInfo}；这里手工初始化一次，保证本类可以脱离 Spring 单独运行。
     */
    @BeforeAll
    static void initMybatisPlusMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                KbDocSnapshot.class);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // TC-S1：生成快照
    // ==================================================================

    @Test
    @DisplayName("TC-S1：首条快照版本号为 1，内容取当前切片拼接结果，操作人记用户名")
    void shouldCreateFirstSnapshotWithVersionOne() {
        KbDocument document = document(100L);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("第一段"), chunk("第二段")));
        when(chunkMapper.selectCount(any())).thenReturn(2L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(null);

        KbDocSnapshot snapshot = service.createSnapshot(document, "更新内容");

        ArgumentCaptor<KbDocSnapshot> captor = ArgumentCaptor.forClass(KbDocSnapshot.class);
        verify(snapshotMapper).insert(captor.capture());
        KbDocSnapshot saved = captor.getValue();
        assertThat(saved.getDocId()).isEqualTo(100L);
        assertThat(saved.getKbId()).isEqualTo(7L);
        assertThat(saved.getVersion()).isEqualTo(1);
        assertThat(saved.getDocTitle()).isEqualTo("制度.txt");
        assertThat(saved.getDocContent()).isEqualTo("第一段\n第二段");
        assertThat(saved.getChunkCount()).isEqualTo(2);
        assertThat(saved.getCreateBy()).isEqualTo("admin");
        assertThat(saved.getRemark()).isEqualTo("更新内容");
        assertThat(snapshot.getVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-S1：已有 v3 时新快照为 v4（版本号单调自增）")
    void shouldIncrementVersion() {
        when(chunkMapper.selectList(any())).thenReturn(List.of());
        when(chunkMapper.selectCount(any())).thenReturn(0L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(3);

        service.createSnapshot(document(100L), null);

        ArgumentCaptor<KbDocSnapshot> captor = ArgumentCaptor.forClass(KbDocSnapshot.class);
        verify(snapshotMapper).insert(captor.capture());
        assertThat(captor.getValue().getVersion()).isEqualTo(4);
    }

    @Test
    @DisplayName("TC-S1：版本号被并发抢占时重算重试（唯一索引兜底 + 重试后成功）")
    void shouldRetryWhenVersionConflict() {
        when(chunkMapper.selectList(any())).thenReturn(List.of());
        when(chunkMapper.selectCount(any())).thenReturn(0L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(5, 6);
        when(snapshotMapper.insert(any(KbDocSnapshot.class)))
                .thenThrow(new DuplicateKeyException("uk_doc_version"))
                .thenReturn(1);

        KbDocSnapshot snapshot = service.createSnapshot(document(100L), null);

        assertThat(snapshot.getVersion()).as("第二次重算后应取 max(6)+1").isEqualTo(7);
        verify(snapshotMapper, times(2)).insert(any(KbDocSnapshot.class));
    }

    @Test
    @DisplayName("TC-S1：连续 3 次版本冲突后抛出业务异常（不会无限重试）")
    void shouldFailAfterMaxRetry() {
        when(chunkMapper.selectList(any())).thenReturn(List.of());
        when(chunkMapper.selectCount(any())).thenReturn(0L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(1);
        when(snapshotMapper.insert(any(KbDocSnapshot.class))).thenThrow(new DuplicateKeyException("uk_doc_version"));

        assertThatThrownBy(() -> service.createSnapshot(document(100L), null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("版本号冲突");
        verify(snapshotMapper, times(3)).insert(any(KbDocSnapshot.class));
    }

    @Test
    @DisplayName("TC-S2：快照生成失败被吞掉（createSnapshotQuietly 返回 null，不抛异常）")
    void shouldSwallowSnapshotFailure() {
        when(chunkMapper.selectList(any())).thenReturn(List.of());
        when(chunkMapper.selectCount(any())).thenReturn(0L);
        when(snapshotMapper.selectMaxVersion(anyLong())).thenThrow(new IllegalStateException("数据库不可用"));

        assertThat(service.createSnapshotQuietly(document(100L), "更新标题")).isNull();
    }

    // ==================================================================
    // TC-S3：列表与详情
    // ==================================================================

    @Test
    @DisplayName("TC-S3：列表按知识库读权限放行，摘要只取前 80 字符")
    void shouldPageSnapshotsWithPreview() {
        when(documentMapper.selectById(100L)).thenReturn(document(100L));
        when(membershipService.canRead(1L, 7L)).thenReturn(true);
        // 分页查询回传传入的 Page 对象本身（空结果），避免 PageResult 拿到 null
        when(snapshotMapper.selectPage(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));

        PageResult<DocSnapshotSummaryResponse> page = service.pageSnapshots(100L, 1, 10);

        assertThat(page.getRecords()).isEmpty();
        assertThat(DocSnapshotSummaryResponse.preview("x".repeat(100))).hasSize(81).endsWith("…");
        assertThat(DocSnapshotSummaryResponse.preview("  短\n文本  ")).isEqualTo("短 文本");
    }

    @Test
    @DisplayName("TC-S3：文档不存在 → DOCUMENT_NOT_FOUND")
    void shouldRejectUnknownDocument() {
        when(documentMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> service.pageSnapshots(404L, 1, 10))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.DOCUMENT_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("TC-S3：快照不存在 → DOC_SNAPSHOT_NOT_FOUND；无读权限 → KB_ACCESS_DENIED")
    void shouldCheckSnapshotExistenceAndReadPermission() {
        when(snapshotMapper.selectById(1L)).thenReturn(null);
        assertThatThrownBy(() -> service.getSnapshot(1L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.DOC_SNAPSHOT_NOT_FOUND.getCode());

        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 100L, 7L, 1, "制度.txt", "正文"));
        when(membershipService.canRead(1L, 7L)).thenReturn(false);
        assertThatThrownBy(() -> service.getSnapshot(2L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.KB_ACCESS_DENIED.getCode());
    }

    // ==================================================================
    // TC-S4：回滚
    // ==================================================================

    @Test
    @DisplayName("TC-S4：回滚恢复标题与正文，并生成新版本快照")
    void shouldRestoreAndCreateNewVersion() {
        KbDocSnapshot target = snapshot(2L, 100L, 7L, 1, "旧标题.txt", "旧正文");
        KbDocument document = document(100L);
        document.setFileName("新标题.txt");
        when(snapshotMapper.selectById(2L)).thenReturn(target);
        when(documentMapper.selectById(100L)).thenReturn(document);
        when(membershipService.canWrite(1L, 7L)).thenReturn(true);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("新正文")), List.of(chunk("旧正文")));
        when(chunkMapper.selectCount(any())).thenReturn(1L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(1);

        DocSnapshotRestoreResponse response = service.restoreSnapshot(2L);

        assertThat(response.isChanged()).isTrue();
        assertThat(response.getRestoredFromVersion()).isEqualTo(1);
        assertThat(response.getNewVersion()).isEqualTo(2);
        assertThat(response.getDocTitle()).isEqualTo("旧标题.txt");
        verify(documentMapper).updateById(document);
        assertThat(document.getFileName()).isEqualTo("旧标题.txt");
        assertThat(document.getChunkCount()).isEqualTo(1);
        // 回滚本身也要留痕：新快照的备注写明来源版本
        ArgumentCaptor<KbDocSnapshot> captor = ArgumentCaptor.forClass(KbDocSnapshot.class);
        verify(snapshotMapper).insert(captor.capture());
        assertThat(captor.getValue().getRemark()).isEqualTo("回滚自 v1");
        assertThat(captor.getValue().getDocContent()).isEqualTo("旧正文");
    }

    @Test
    @DisplayName("TC-S4：内容已与目标版本一致时幂等返回，不写库、不产生新版本")
    void shouldBeIdempotentWhenContentAlreadyMatches() {
        KbDocSnapshot target = snapshot(2L, 100L, 7L, 1, "制度.txt", "同一份正文");
        KbDocument document = document(100L);
        when(snapshotMapper.selectById(2L)).thenReturn(target);
        when(documentMapper.selectById(100L)).thenReturn(document);
        when(membershipService.canWrite(1L, 7L)).thenReturn(true);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("同一份正文")));

        DocSnapshotRestoreResponse response = service.restoreSnapshot(2L);

        assertThat(response.isChanged()).isFalse();
        assertThat(response.getNewVersion()).isNull();
        assertThat(response.getMessage()).contains("无需回滚");
        verify(documentMapper, never()).updateById(any(KbDocument.class));
        verify(snapshotMapper, never()).insert(any(KbDocSnapshot.class));
        verify(chunkMapper, never()).delete(any());
    }

    @Test
    @DisplayName("TC-S4：快照对应文档已不存在 → 拒绝回滚")
    void shouldRejectRestoreWhenDocumentMissing() {
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 100L, 7L, 1, "标题", "正文"));
        when(documentMapper.selectById(100L)).thenReturn(null);

        assertThatThrownBy(() -> service.restoreSnapshot(2L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("文档已不存在");
        verify(documentMapper, never()).updateById(any(KbDocument.class));
    }

    @Test
    @DisplayName("TC-S4：快照与文档不属于同一知识库 → 拒绝回滚（防跨库覆盖）")
    void shouldRejectRestoreAcrossKnowledgeBase() {
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 100L, 7L, 1, "标题", "正文"));
        KbDocument other = document(100L);
        other.setKbId(8L);
        when(documentMapper.selectById(100L)).thenReturn(other);

        assertThatThrownBy(() -> service.restoreSnapshot(2L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不属于同一知识库");
        verify(documentMapper, never()).updateById(any(KbDocument.class));
    }

    @Test
    @DisplayName("TC-S4：对知识库没有写权限 → KB_ACCESS_DENIED")
    void shouldRejectRestoreWithoutWritePermission() {
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 100L, 7L, 1, "标题", "正文"));
        when(documentMapper.selectById(100L)).thenReturn(document(100L));
        when(membershipService.canWrite(1L, 7L)).thenReturn(false);

        assertThatThrownBy(() -> service.restoreSnapshot(2L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(ResultCode.KB_ACCESS_DENIED.getCode());
    }

    @Test
    @DisplayName("TC-S4：回滚成功但新快照生成失败时，回滚结果仍然返回（新版本为 null）")
    void shouldStillReportRestoreWhenSnapshotCreationFails() {
        when(snapshotMapper.selectById(2L)).thenReturn(snapshot(2L, 100L, 7L, 1, "旧标题", "旧正文"));
        KbDocument document = document(100L);
        when(documentMapper.selectById(100L)).thenReturn(document);
        when(membershipService.canWrite(1L, 7L)).thenReturn(true);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("新正文")), List.of(chunk("旧正文")));
        when(snapshotMapper.selectMaxVersion(anyLong())).thenThrow(new IllegalStateException("快照库不可用"));

        DocSnapshotRestoreResponse response = service.restoreSnapshot(2L);

        assertThat(response.isChanged()).isTrue();
        assertThat(response.getNewVersion()).isNull();
        assertThat(response.getMessage()).contains("新版本快照生成失败");
        verify(documentMapper).updateById(document);
    }

    // ==================================================================
    // TC-S5【P2-23】：知识库级快照策略隔离
    // ==================================================================

    @Test
    @DisplayName("TC-S5：知识库关闭快照 → 不生成任何快照，也不写生成审计")
    void shouldSkipSnapshotWhenKnowledgeBaseDisabled() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(7L);
        kb.setSnapshotEnabled(0);
        when(knowledgeBaseMapper.selectById(7L)).thenReturn(kb);

        KbDocSnapshot snapshot = service.createSnapshot(document(100L), "更新标题");

        assertThat(snapshot).as("知识库关闭快照时应返回 null（不生成版本）").isNull();
        verify(snapshotMapper, never()).insert(any(KbDocSnapshot.class));
        verify(auditService, never()).recordAsync(any());
    }

    @Test
    @DisplayName("TC-S5：知识库关闭快照 → 绕过异常也返回 null（静默路径同样遵守开关）")
    void shouldSkipQuietlyWhenKnowledgeBaseDisabled() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(7L);
        kb.setSnapshotEnabled(0);
        when(knowledgeBaseMapper.selectById(7L)).thenReturn(kb);

        assertThat(service.createSnapshotQuietly(document(100L), "更新内容")).isNull();
        verify(snapshotMapper, never()).insert(any(KbDocSnapshot.class));
    }

    @Test
    @DisplayName("TC-S5：知识库自定义上限（3）覆盖全局（10）——写入前按知识库上限裁剪")
    void shouldTrimByKnowledgeBaseMaxCount() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(7L);
        kb.setSnapshotEnabled(1);
        kb.setSnapshotMaxCount(3);
        when(knowledgeBaseMapper.selectById(7L)).thenReturn(kb);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("正文")));
        when(chunkMapper.selectCount(any())).thenReturn(1L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(3);
        // 已满 3 条：应保留最新 max-1=2 条
        when(snapshotMapper.selectCount(any())).thenReturn(3L);
        when(snapshotMapper.selectKeptMinVersion(100L, 2)).thenReturn(3);
        when(snapshotMapper.selectList(any())).thenReturn(List.of(snapshotEntity(11L), snapshotEntity(12L)));
        when(snapshotMapper.deleteByIds(any())).thenReturn(2);

        KbDocSnapshot snapshot = service.createSnapshot(document(100L), "更新内容");

        assertThat(snapshot).isNotNull();
        assertThat(snapshot.getVersion()).isEqualTo(4);
        verify(snapshotMapper).selectKeptMinVersion(100L, 2);
        verify(snapshotMapper).deleteByIds(any());
    }

    @Test
    @DisplayName("TC-S5：知识库未配置（或已不存在）→ 回落全局配置")
    void shouldFallbackToGlobalPolicy() {
        when(knowledgeBaseMapper.selectById(7L)).thenReturn(null);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("正文")));
        when(chunkMapper.selectCount(any())).thenReturn(1L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(1);
        when(snapshotMapper.selectCount(any())).thenReturn(1L);

        KbDocSnapshot snapshot = service.createSnapshot(document(100L), "更新标题");

        assertThat(snapshot).isNotNull();
        assertThat(snapshot.getVersion()).isEqualTo(2);
        // 全局上限 10 → 当前 1 条，未到上限，不触发裁剪
        verify(snapshotMapper, never()).selectKeptMinVersion(anyLong(), anyInt());
    }

    @Test
    @DisplayName("TC-S5：快照生成审计带 kb 快照策略标识（来源 / 开关 / 上限 / 保留天数）")
    void shouldAuditSnapshotCreationWithPolicy() throws Exception {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(7L);
        kb.setSnapshotEnabled(1);
        kb.setSnapshotMaxCount(20);
        kb.setSnapshotRetainDays(180);
        when(knowledgeBaseMapper.selectById(7L)).thenReturn(kb);
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("正文")));
        when(chunkMapper.selectCount(any())).thenReturn(1L);
        when(snapshotMapper.selectMaxVersion(100L)).thenReturn(null);

        service.createSnapshot(document(100L), "更新标题");

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordAsync(captor.capture());
        AuditRecordContext context = captor.getValue();
        assertThat(context.getAction()).isEqualTo("SNAPSHOT_CREATE");
        assertThat(context.getModule()).isEqualTo("DOCUMENT");
        assertThat(context.getKbId()).isEqualTo(7L);
        assertThat(context.getDocId()).isEqualTo(100L);
        assertThat(context.getAfterSnapshot())
                .contains("source=KB")
                .contains("maxCountPerDoc=20")
                .contains("retainDays=180")
                .contains("\"version\":1");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static KbDocSnapshot snapshotEntity(Long id) {
        KbDocSnapshot entity = new KbDocSnapshot();
        entity.setId(id);
        return entity;
    }

    private static KbDocument document(Long id) {
        KbDocument document = new KbDocument();
        document.setId(id);
        document.setKbId(7L);
        document.setFileName("制度.txt");
        return document;
    }

    private static KbChunk chunk(String content) {
        KbChunk chunk = new KbChunk();
        chunk.setContent(content);
        return chunk;
    }

    private static KbDocSnapshot snapshot(Long id, Long docId, Long kbId, int version, String title, String content) {
        KbDocSnapshot snapshot = new KbDocSnapshot();
        snapshot.setId(id);
        snapshot.setDocId(docId);
        snapshot.setKbId(kbId);
        snapshot.setVersion(version);
        snapshot.setDocTitle(title);
        snapshot.setDocContent(content);
        return snapshot;
    }
}
