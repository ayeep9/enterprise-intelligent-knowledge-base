package com.enterprise.kb.document.service;

import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.storage.FileStorage;
import com.enterprise.kb.document.config.UploadProperties;
import com.enterprise.kb.document.dto.UploadCheckRequest;
import com.enterprise.kb.document.dto.UploadCheckResponse;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.entity.KbUploadTask;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.mapper.KbUploadTaskMapper;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.enterprise.kb.storage.StorageProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-02/D11】秒传冲突与覆盖上传单元测试。
 *
 * <p>缺陷现场：秒传判定只看"同库同 MD5 有没有存活文档"，命中就直接返回旧文档。
 * 于是<b>同名同内容的文件永远无法覆盖</b>——想更新一版内容完全相同的文件，
 * 用户只能"先删除、再上传"，而删除又走回收站，操作链变成删→传→（发现还在回收站）→彻底删。</p>
 *
 * <p>修复口径：请求携带 {@code overwrite=true} 时<b>跳过秒传</b>，在落库前把同 MD5 的存活旧文档
 * 软删（移入回收站，可恢复），再插入新文档；覆盖意图同时持久化到上传任务，
 * 断点续传/进程重启后仍能正确执行。三条路径（秒传命中 / 覆盖 / 并发去重）各自埋点，
 * 便于线上回答"这次上传到底走了哪条分支"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02/D11 秒传与覆盖上传")
class DocumentServiceOverwriteTest {

    private static final Long KB_ID = 100L;

    private static final Long USER_ID = 7L;

    private static final String MD5 = "0123456789abcdef0123456789abcdef";

    private KbDocumentMapper documentMapper;

    private KbUploadTaskMapper uploadTaskMapper;

    private KnowledgeBaseMapper knowledgeBaseMapper;

    private KbMembershipService membershipService;

    private FileStorage fileStorage;

    private UploadProperties uploadProperties;

    private DocumentParseTaskEnqueuer parseTaskEnqueuer;

    private com.enterprise.kb.vector.service.VectorDeleteService vectorDeleteService;

    private DocumentService documentService;

    @BeforeEach
    void setUp() throws Exception {
        documentMapper = org.mockito.Mockito.mock(KbDocumentMapper.class);
        uploadTaskMapper = org.mockito.Mockito.mock(KbUploadTaskMapper.class);
        knowledgeBaseMapper = org.mockito.Mockito.mock(KnowledgeBaseMapper.class);
        membershipService = org.mockito.Mockito.mock(KbMembershipService.class);
        fileStorage = org.mockito.Mockito.mock(FileStorage.class);
        uploadProperties = new UploadProperties();
        parseTaskEnqueuer = org.mockito.Mockito.mock(DocumentParseTaskEnqueuer.class);
        StorageProperties storageProperties = new StorageProperties();
        vectorDeleteService = org.mockito.Mockito.mock(com.enterprise.kb.vector.service.VectorDeleteService.class);

        documentService = new DocumentService(
                documentMapper,
                uploadTaskMapper,
                knowledgeBaseMapper,
                org.mockito.Mockito.mock(DocCountRedisStore.class),
                membershipService,
                fileStorage,
                storageProperties,
                uploadProperties,
                org.mockito.Mockito.mock(DocumentParsePersistence.class),
                org.mockito.Mockito.mock(org.springframework.context.ApplicationEventPublisher.class),
                parseTaskEnqueuer,
                org.mockito.Mockito.mock(DocumentTextStore.class),
                org.mockito.Mockito.mock(DocSnapshotService.class),
                vectorDeleteService);

        org.mockito.Mockito.when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        org.mockito.Mockito.when(membershipService.canWrite(USER_ID, KB_ID)).thenReturn(true);

        LoginUser user = new LoginUser(USER_ID, "tester", "x", "测试用户", 1,
                Set.of("ROLE_KB_MANAGER"), Set.of("doc:upload"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("TC-D11-01 overwrite=false 仍走秒传：直接返回已存在文档，不建上传任务")
    void instantUploadWhenOverwriteIsFalse() {
        KbDocument existing = document(9001L);
        org.mockito.Mockito.when(documentMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(existing);

        UploadCheckResponse response = documentService.checkUpload(request(false));

        assertThat(response.isInstantUpload()).isTrue();
        assertThat(response.getDocumentId()).isEqualTo(9001L);
        org.mockito.Mockito.verify(uploadTaskMapper, org.mockito.Mockito.never())
                .insert(org.mockito.ArgumentMatchers.<KbUploadTask>any());
    }

    @Test
    @DisplayName("TC-D11-02 overwrite=true 跳过秒传：新建上传任务并持久化覆盖意图")
    void overwriteSkipsInstantUploadAndPersistsIntent() {
        org.mockito.Mockito.when(documentMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(document(9001L));
        org.mockito.Mockito.when(uploadTaskMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(null);
        org.mockito.Mockito.when(fileStorage.initMultipartUpload(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn("upload-1");

        UploadCheckResponse response = documentService.checkUpload(request(true));

        assertThat(response.isInstantUpload()).isFalse();
        org.mockito.ArgumentCaptor<KbUploadTask> captor =
                org.mockito.ArgumentCaptor.forClass(KbUploadTask.class);
        org.mockito.Mockito.verify(uploadTaskMapper).insert(captor.capture());
        assertThat(captor.getValue().getOverwrite())
                .as("覆盖意图必须随任务落库，否则 completeUpload 无法执行替换")
                .isEqualTo(1);
        assertThat(captor.getValue().getUploadId()).isEqualTo("upload-1");
    }

    @Test
    @DisplayName("TC-D11-03 overwrite=true 且无同 MD5 文档时也正常建任务（不误伤普通上传）")
    void overwriteWithoutConflictStillWorks() {
        org.mockito.Mockito.when(documentMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(null);
        org.mockito.Mockito.when(uploadTaskMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(null);
        org.mockito.Mockito.when(fileStorage.initMultipartUpload(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn("upload-2");

        UploadCheckResponse response = documentService.checkUpload(request(true));

        assertThat(response.isInstantUpload()).isFalse();
        assertThat(response.getUploadId()).isEqualTo("upload-2");
    }

    @Test
    @DisplayName("TC-D11-04 续传任务会把覆盖意图补写回任务（普通上传→覆盖的切换）")
    void resumableTaskSyncsOverwriteIntent() {
        org.mockito.Mockito.when(documentMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(document(9001L));
        KbUploadTask resumable = new KbUploadTask();
        resumable.setId(1L);
        resumable.setUploadId("upload-resume");
        resumable.setKbId(KB_ID);
        resumable.setFileMd5(MD5);
        resumable.setUploaderId(USER_ID);
        resumable.setStatus(KbUploadTask.STATUS_UPLOADING);
        resumable.setChunkSize(5 * 1024 * 1024);
        resumable.setTotalChunks(1);
        resumable.setOverwrite(0);
        org.mockito.Mockito.when(uploadTaskMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(resumable);
        org.mockito.Mockito.when(fileStorage.listParts(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(List.of());

        UploadCheckResponse response = documentService.checkUpload(request(true));

        assertThat(response.getUploadId()).isEqualTo("upload-resume");
        org.mockito.Mockito.verify(uploadTaskMapper).updateById(resumable);
        assertThat(resumable.getOverwrite()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-D11-05 单文件覆盖上传：旧文档软删 + 清向量，新文档正常落库")
    void simpleOverwriteReplacesAliveDocument() throws Exception {
        org.mockito.Mockito.when(documentMapper.selectOne(org.mockito.ArgumentMatchers.any()))
                .thenReturn(document(9001L));
        org.mockito.Mockito.when(documentMapper.insert(org.mockito.ArgumentMatchers.any(KbDocument.class)))
                .thenReturn(1);
        org.springframework.mock.web.MockMultipartFile file =
                new org.springframework.mock.web.MockMultipartFile("file", "report.txt", "text/plain",
                        "coverage".getBytes());

        documentService.simpleUpload(KB_ID, file, MD5, true);

        org.mockito.Mockito.verify(documentMapper).softDeleteById(9001L);
        // 切片保留可恢复，但向量必须清掉，否则被覆盖的旧内容仍会被检索命中
        org.mockito.Mockito.verify(vectorDeleteService).vectorBatchDelete(9001L, KB_ID, List.of());
        org.mockito.Mockito.verify(documentMapper).insert(org.mockito.ArgumentMatchers.any(KbDocument.class));
    }

    /**
     *
     * @param overwrite 是否覆盖
     * @return 请求体
     */
    private UploadCheckRequest request(boolean overwrite) {
        UploadCheckRequest request = new UploadCheckRequest();
        request.setKbId(KB_ID);
        request.setFileName("report.txt");
        request.setFileSize(1024L);
        request.setFileMd5(MD5);
        request.setChunkSize(5 * 1024 * 1024);
        request.setOverwrite(overwrite);
        return request;
    }

    /**
     * 构造一个存活文档。
     *
     * @param id 主键
     * @return 文档实体
     */
    private KbDocument document(Long id) {
        KbDocument document = new KbDocument();
        document.setId(id);
        document.setKbId(KB_ID);
        document.setFileMd5(MD5);
        document.setFileName("report.txt");
        document.setStatus(KbDocument.STATUS_SUCCESS);
        return document;
    }
}

