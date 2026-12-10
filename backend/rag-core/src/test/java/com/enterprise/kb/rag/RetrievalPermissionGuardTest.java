package com.enterprise.kb.rag;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.vector.dto.SearchHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-01】检索前置权限校验与召回后二次校验单元测试。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-01：检索权限校验（前置拦截 + 召回后兜底）")
@org.junit.jupiter.api.Tag("unit")
class RetrievalPermissionGuardTest {

    private static final long PRIVATE_KB = 9101L;
    private static final long OTHER_KB = 9102L;
    private static final long PUBLIC_KB = 9103L;

    private final KbMembershipService membershipService = mock(KbMembershipService.class);
    private final OperationAuditService auditService = mock(OperationAuditService.class);

    private RetrievalPermissionGuard guard;

    @BeforeEach
    void setUp() {
        guard = new RetrievalPermissionGuard(membershipService, auditService);
        // 当前用户可见：自己的私有库 + 公共库（模拟 KbMembershipService 的真实口径）
        when(membershipService.listAccessibleKbIds(any())).thenReturn(List.of(PRIVATE_KB, PUBLIC_KB));
    }

    /**
     * 构造命中项。
     *
     * @param chunkId 分片ID
     * @param kbId    知识库ID
     * @return 命中项
     */
    private SearchHit hit(long chunkId, Long kbId) {
        return SearchHit.builder().chunkId(chunkId).docId(chunkId * 10).kbId(kbId)
                .content("content-" + chunkId).score(0.9f).build();
    }

    @Test
    @DisplayName("TC-G1：请求的库全部无权 → 抛 30019 并写越权审计")
    void shouldDenyWhenAllRequestedKbsForbidden() {
        assertThatThrownBy(() -> guard.resolveScope(List.of(OTHER_KB), "查询他人私有库"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(ResultCode.RAG_KB_ACCESS_DENIED.getCode()));

        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService, atLeastOnce()).recordAsync(captor.capture());
        AuditRecordContext audit = captor.getValue();
        assertThat(audit.getAction()).isEqualTo(RetrievalPermissionGuard.AUDIT_ACCESS_DENIED);
        assertThat(audit.getModule()).isEqualTo(RetrievalPermissionGuard.AUDIT_MODULE);
        assertThat(audit.getResult()).isEqualTo("FAIL");
        assertThat(audit.getAfterSnapshot()).contains("deniedKbIds\":[" + OTHER_KB + "]");
    }

    @Test
    @DisplayName("TC-G2：部分库无权 → 收窄到有权范围并留痕（不阻断本次检索）")
    void shouldNarrowScopeWhenPartiallyForbidden() {
        List<Long> scope = guard.resolveScope(List.of(PRIVATE_KB, OTHER_KB), "混合请求");

        assertThat(scope).containsExactly(PRIVATE_KB);
        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordAsync(captor.capture());
        assertThat(captor.getValue().getAction()).isEqualTo(RetrievalPermissionGuard.AUDIT_SCOPE_NARROWED);
        assertThat(captor.getValue().getAfterSnapshot()).contains("allowedKbIds\":[" + PRIVATE_KB + "]");
    }

    @Test
    @DisplayName("TC-G3：未指定知识库 → 范围=用户可见集合（公共库天然放行），不写审计")
    void shouldUseAccessibleScopeWhenNotSpecified() {
        List<Long> scope = guard.resolveScope(null, "全库查询");
        assertThat(scope).containsExactly(PRIVATE_KB, PUBLIC_KB);
        verify(auditService, never()).recordAsync(any());
    }

    @Test
    @DisplayName("TC-G4：召回后二次校验剔除越权分片并给出剔除明细")
    void shouldFilterUnauthorizedHits() {
        List<SearchHit> hits = List.of(hit(1L, PRIVATE_KB), hit(2L, OTHER_KB), hit(3L, PUBLIC_KB),
                hit(4L, null));

        RetrievalPermissionGuard.FilterResult result = guard.filterHits(hits, List.of(PRIVATE_KB, PUBLIC_KB));

        assertThat(result.hits()).extracting(SearchHit::getChunkId).containsExactly(1L, 3L);
        assertThat(result.filteredCount()).isEqualTo(2);
        assertThat(result.removedDetail()).hasSize(2);
        assertThat(result.removedDetail().get(0)).contains("chunkId=2", "知识库不在可见范围");
    }

    @Test
    @DisplayName("TC-G5：全部在范围内时不剔除、计数为 0；空召回安全返回")
    void shouldKeepAllAuthorizedHits() {
        RetrievalPermissionGuard.FilterResult kept = guard.filterHits(
                List.of(hit(11L, PRIVATE_KB)), List.of(PRIVATE_KB));
        assertThat(kept.filteredCount()).isZero();
        assertThat(kept.hits()).hasSize(1);
        assertThat(kept.removedDetail()).isEmpty();

        RetrievalPermissionGuard.FilterResult empty = guard.filterHits(List.of(), List.of(PRIVATE_KB));
        assertThat(empty.hits()).isEmpty();
        assertThat(empty.filteredCount()).isZero();
    }
}
