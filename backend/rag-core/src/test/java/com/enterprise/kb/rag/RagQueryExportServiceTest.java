package com.enterprise.kb.rag;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.dto.RagQueryExportItemVO;
import com.enterprise.kb.rag.dto.RagQueryExportQuery;
import com.enterprise.kb.rag.dto.RagQueryExportSubmitRequest;
import com.enterprise.kb.rag.dto.RagQueryExportTaskResponse;
import com.enterprise.kb.rag.export.RagExportMetadata;
import com.enterprise.kb.rag.export.RagExportStorage;
import com.enterprise.kb.rag.export.RagExportStore;
import com.enterprise.kb.rag.export.RagQueryExportProperties;
import com.enterprise.kb.rag.mapper.RagQueryExportMapper;
import com.enterprise.kb.rag.service.RagQueryExportService;
import com.enterprise.kb.rag.trace.RagSlowQueryProperties;
import com.enterprise.kb.rag.trace.RagSlowThresholdStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-15】管理端分页 / CSV 导出 / 下载校验的单元测试。
 *
 * <p>覆盖四类关注点：<b>数据权限</b>（普通用户强制自限、越权只过滤不报错）、
 * <b>参数校验</b>（时间跨度、反馈类型白名单）、<b>脱敏</b>（用户ID掩码、query 截断、CSV 转义）、
 * <b>导出口径</b>（单次上限、过期/归属/不存在）。</p>
 *
 * <p>Mock 使用 LENIENT：本类按"每个用例只关心自己那几个参数"的方式断言，
 * 全局严格模式会因未使用的桩报错，反而遮蔽真正的参数错误。</p>
 *
 * @author 企业智能知识库项目组
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("P3-15 检索历史导出：分页、导出与下载校验")
@org.junit.jupiter.api.Tag("unit")
class RagQueryExportServiceTest {

    /** 当前登录用户ID（普通用户） */
    private static final long ME = 1001L;

    @Mock
    private RagQueryExportMapper exportMapper;

    @Mock
    private KbMembershipService kbMembershipService;

    @Mock
    private RagSlowThresholdStore slowThresholdStore;

    @Mock
    private RagExportStorage exportStorage;

    @Mock
    private RagExportStore exportStore;

    private RagQueryExportProperties properties;

    private RagSlowQueryProperties slowProperties;

    private RagQueryExportService service;

    @BeforeEach
    void setUp() {
        properties = new RagQueryExportProperties();
        properties.setEnabled(true);
        properties.setMaxRows(3);
        properties.setBucket("kb-rag-export");
        properties.setRetentionHours(72);
        properties.setCleanBatchSize(10);
        properties.setMaxRangeDays(90);
        properties.setDefaultRangeDays(7);
        properties.setQueryMaxLength(10);
        properties.setFileNameTraceLength(12);

        slowProperties = new RagSlowQueryProperties();
        slowProperties.setThresholdMs(1000L);

        service = new RagQueryExportService(exportMapper, kbMembershipService, properties, slowProperties,
                slowThresholdStore, exportStorage, exportStore, new ObjectMapper());

        login(ME, false);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------------
    // 分页：数据权限与参数校验
    // ------------------------------------------------------------------

    @Test
    @DisplayName("TC-Q1 普通用户：强制按自身 userId 过滤，并追加可读知识库范围")
    void page_scopesToOwnRecordsAndAccessibleKbs() {
        when(kbMembershipService.listAccessibleKbIds(ME)).thenReturn(List.of(11L, 12L));
        when(exportMapper.countPage(any(), any(), eq(ME), isNull(), eq("[11,12]"), isNull(), isNull()))
                .thenReturn(0L);

        PageResult<RagQueryExportItemVO> result = service.page(new RagQueryExportQuery());

        assertThat(result.getTotal()).isZero();
        verify(exportMapper).countPage(any(), any(), eq(ME), isNull(), eq("[11,12]"), isNull(), isNull());
        verify(exportMapper, never()).selectPage(any(), any(), any(), any(), any(), any(), any(),
                anyLong(), anyLong());
    }

    @Test
    @DisplayName("TC-Q2 管理员：不按 userId 过滤，可显式指定 userId，并回填慢查询标记")
    void page_adminMayFilterAnyUser() {
        login(1L, true);
        when(exportMapper.countPage(any(), any(), eq(77L), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(1L);
        when(exportMapper.selectPage(any(), any(), eq(77L), isNull(), isNull(), isNull(), isNull(),
                anyLong(), anyLong())).thenReturn(List.of(item(900L)));

        RagQueryExportQuery query = new RagQueryExportQuery();
        query.setUserId(77L);
        PageResult<RagQueryExportItemVO> result = service.page(query);

        assertThat(result.getRecords()).hasSize(1);
        assertThat(result.getRecords().get(0).getSlowFlag()).isFalse();
        assertThat(result.getRecords().get(0).getSlowThresholdMs()).isEqualTo(1000L);
        assertThat(result.getRecords().get(0).getKbIds()).containsExactly(11L);
    }

    @Test
    @DisplayName("TC-Q3 普通用户没有任何可读知识库：直接返回空页，不发起 SQL")
    void page_emptyScopeShortCircuits() {
        when(kbMembershipService.listAccessibleKbIds(ME)).thenReturn(List.of());

        PageResult<RagQueryExportItemVO> result = service.page(new RagQueryExportQuery());

        assertThat(result.getRecords()).isEmpty();
        verify(exportMapper, never()).countPage(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("TC-Q4 时间跨度超过 90 天或首尾倒置：统一 10001")
    void page_rejectsIllegalRange() {
        RagQueryExportQuery tooWide = new RagQueryExportQuery();
        tooWide.setStartTime(LocalDateTime.now().minusDays(91));
        tooWide.setEndTime(LocalDateTime.now());
        assertThatThrownBy(() -> service.page(tooWide))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ResultCode.PARAM_ERROR.getCode());

        RagQueryExportQuery reversed = new RagQueryExportQuery();
        reversed.setStartTime(LocalDateTime.now());
        reversed.setEndTime(LocalDateTime.now().minusDays(1));
        assertThatThrownBy(() -> service.page(reversed))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ResultCode.PARAM_ERROR.getCode());
    }

    @Test
    @DisplayName("TC-Q5 慢查询筛选：单库筛选优先使用该库的 Redis 覆盖阈值")
    void page_usesKbThresholdOverride() {
        when(kbMembershipService.listAccessibleKbIds(ME)).thenReturn(List.of(11L));
        when(slowThresholdStore.get(11L)).thenReturn(OptionalLong.of(300L));
        when(exportMapper.countPage(any(), any(), eq(ME), eq("[11]"), eq("[11]"), isNull(), eq(300L)))
                .thenReturn(1L);
        when(exportMapper.selectPage(any(), any(), eq(ME), eq("[11]"), eq("[11]"), isNull(), eq(300L),
                anyLong(), anyLong())).thenReturn(List.of(item(400L)));

        RagQueryExportQuery query = new RagQueryExportQuery();
        query.setKbIds(List.of(11L));
        query.setSlowOnly(true);
        PageResult<RagQueryExportItemVO> result = service.page(query);

        assertThat(result.getRecords()).hasSize(1);
        assertThat(result.getRecords().get(0).getSlowFlag()).isTrue();
        assertThat(result.getRecords().get(0).getSlowThresholdMs()).isEqualTo(300L);
    }

    @Test
    @DisplayName("TC-Q6 反馈类型白名单：非法值直接 10001")
    void page_rejectsUnknownFeedbackType() {
        RagQueryExportQuery query = new RagQueryExportQuery();
        query.setFeedbackType("angry");
        assertThatThrownBy(() -> service.page(query))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("反馈类型");
    }

    // ------------------------------------------------------------------
    // 导出：上限、脱敏、上传与元信息
    // ------------------------------------------------------------------

    @Test
    @DisplayName("TC-E1 超过单次上限：明确报错且不上传任何对象")
    void submitExport_rejectsOverLimit() {
        when(kbMembershipService.listAccessibleKbIds(ME)).thenReturn(List.of(11L));
        when(exportMapper.selectExportRows(any(), any(), eq(ME), isNull(), eq("[11]"), isNull(), isNull(),
                eq(4L))).thenReturn(List.of(item(1L), item(1L), item(1L), item(1L)));

        assertThatThrownBy(() -> service.submitExport(new RagQueryExportSubmitRequest()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("超过单次导出上限");

        verify(exportStorage, never()).upload(anyString(), any(), anyString());
        verify(exportStore, never()).save(any(), any());
    }

    @Test
    @DisplayName("TC-E2 导出成功：对象键按天分目录、元信息 TTL=保留期+24h、返回下载地址而非存储地址")
    void submitExport_uploadsAndReturnsDownloadUrl() {
        when(kbMembershipService.listAccessibleKbIds(ME)).thenReturn(List.of(11L));
        when(exportMapper.selectExportRows(any(), any(), eq(ME), isNull(), eq("[11]"), isNull(), isNull(),
                eq(4L))).thenReturn(List.of(item(900L)));
        when(exportMapper.selectKbNames(anyList())).thenReturn(List.of());

        RagQueryExportTaskResponse response = service.submitExport(new RagQueryExportSubmitRequest());

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> contentCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(exportStorage).upload(keyCaptor.capture(), contentCaptor.capture(), eq("text/csv; charset=UTF-8"));

        assertThat(keyCaptor.getValue()).matches("\\d{8}/[0-9a-f]{32}\\.csv");
        assertThat((long) contentCaptor.getValue().length).isEqualTo(response.getByteSize());
        assertThat(response.getExportId()).hasSize(32).doesNotContain("-");
        assertThat(response.getDownloadUrl())
                .isEqualTo("/api/rag/query-export/" + response.getExportId() + "/download");
        assertThat(response.getFileName()).startsWith("rag-query-history-").endsWith(".csv");
        assertThat(response.getRowCount()).isEqualTo(1);
        assertThat(response.getExpiresAt()).isEqualTo(response.getCreatedAt().plusHours(72));

        ArgumentCaptor<RagExportMetadata> metaCaptor = ArgumentCaptor.forClass(RagExportMetadata.class);
        verify(exportStore).save(metaCaptor.capture(), eq(Duration.ofHours(96)));
        assertThat(metaCaptor.getValue().getUserId()).isEqualTo(ME);
        assertThat(metaCaptor.getValue().getObjectKey()).isEqualTo(keyCaptor.getValue());
    }

    @Test
    @DisplayName("TC-E3 CSV 脱敏：用户ID掩码、query 截断、不含切片摘要、逗号与引号正确转义")
    void submitExport_masksAndEscapesCsv() {
        when(kbMembershipService.listAccessibleKbIds(ME)).thenReturn(List.of(11L));
        RagQueryExportItemVO row = item(900L);
        row.setQueryText("这是一段很长的查询,带\"引号\"");
        when(exportMapper.selectExportRows(any(), any(), eq(ME), isNull(), eq("[11]"), isNull(), isNull(),
                eq(4L))).thenReturn(List.of(row));
        when(exportMapper.selectKbNames(anyList())).thenReturn(List.of());

        service.submitExport(new RagQueryExportSubmitRequest());

        ArgumentCaptor<byte[]> captor = ArgumentCaptor.forClass(byte[].class);
        verify(exportStorage).upload(anyString(), captor.capture(), anyString());
        String csv = new String(captor.getValue(), StandardCharsets.UTF_8);

        assertThat(csv).startsWith("\uFEFF查询时间,用户,查询文本");
        assertThat(csv).contains("1***1");
        assertThat(csv).doesNotContain("doc=1;chunk=2");
        // query 截断到 10 字符（末尾是逗号）→ 加省略号 → 整体含逗号，按 CSV 规则加引号
        assertThat(csv).contains("\"这是一段很长的查询,…\"");
    }

    @Test
    @DisplayName("TC-E4 导出开关关闭：直接拒绝")
    void submitExport_rejectedWhenDisabled() {
        properties.setEnabled(false);
        assertThatThrownBy(() -> service.submitExport(new RagQueryExportSubmitRequest()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未启用");
    }

    // ------------------------------------------------------------------
    // 下载：不存在 / 越权 / 过期 / 存储兜底
    // ------------------------------------------------------------------

    @Test
    @DisplayName("TC-D1 exportId 不存在：30021")
    void download_notFound() {
        when(exportStore.find("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.download("missing"))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ResultCode.RAG_EXPORT_NOT_FOUND.getCode());
    }

    @Test
    @DisplayName("TC-D2 非本人且非管理员：30023，且不读取对象存储")
    void download_forbiddenForOtherUser() {
        when(exportStore.find("exp1")).thenReturn(Optional.of(metadata(2002L, LocalDateTime.now().plusHours(1))));

        assertThatThrownBy(() -> service.download("exp1"))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ResultCode.RAG_EXPORT_FORBIDDEN.getCode());
        verify(exportStorage, never()).download(anyString());
    }

    @Test
    @DisplayName("TC-D3 已过期：30022")
    void download_expired() {
        when(exportStore.find("exp2")).thenReturn(Optional.of(metadata(ME, LocalDateTime.now().minusMinutes(1))));

        assertThatThrownBy(() -> service.download("exp2"))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ResultCode.RAG_EXPORT_EXPIRED.getCode());
    }

    @Test
    @DisplayName("TC-D4 对象已被清理（宽限期内元信息还在）：按过期返回 30022，不泄露存储异常")
    void download_storageMissingTreatedAsExpired() {
        when(exportStore.find("exp3")).thenReturn(Optional.of(metadata(ME, LocalDateTime.now().plusHours(1))));
        when(exportStorage.download(anyString())).thenThrow(new IllegalStateException("NoSuchKey"));

        assertThatThrownBy(() -> service.download("exp3"))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ResultCode.RAG_EXPORT_EXPIRED.getCode());
    }

    @Test
    @DisplayName("TC-D5 管理员可下载他人导出文件")
    void download_adminAllowed() {
        login(1L, true);
        when(exportStore.find("exp4")).thenReturn(Optional.of(metadata(2002L, LocalDateTime.now().plusHours(1))));
        when(exportStorage.download(anyString())).thenReturn("a,b".getBytes(StandardCharsets.UTF_8));

        RagQueryExportService.ExportFile file = service.download("exp4");

        assertThat(file.fileName()).isEqualTo("rag-query-history-abc.csv");
        assertThat(file.content()).isEqualTo("a,b".getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private void login(Long userId, boolean admin) {
        Set<String> roles = admin ? Set.of("ROLE_ADMIN") : Set.of("ROLE_USER");
        LoginUser loginUser = new LoginUser(userId, "user" + userId, null, "测试用户", 1, roles,
                Set.of("monitor:view"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, List.of()));
    }

    private RagQueryExportItemVO item(Long elapsedMs) {
        return RagQueryExportItemVO.builder()
                .id(1L)
                .userId(ME)
                .kbIdsJson("[11]")
                .queryText("台风路径")
                .topK(5)
                .minScore(0.5)
                .searchMode("single")
                .elapsedMs(elapsedMs)
                .status("success")
                .chunkCount(2)
                .chunkSummary("doc=1;chunk=2;score=0.9")
                .createTime(LocalDateTime.of(2026, 10, 27, 20, 0, 0))
                .build();
    }

    private RagExportMetadata metadata(Long userId, LocalDateTime expiresAt) {
        return RagExportMetadata.builder()
                .exportId("exp")
                .userId(userId)
                .fileName("rag-query-history-abc.csv")
                .objectKey("20261027/exp4.csv")
                .rowCount(1)
                .byteSize(3L)
                .createdAt(LocalDateTime.now().minusHours(1))
                .expiresAt(expiresAt)
                .build();
    }
}
