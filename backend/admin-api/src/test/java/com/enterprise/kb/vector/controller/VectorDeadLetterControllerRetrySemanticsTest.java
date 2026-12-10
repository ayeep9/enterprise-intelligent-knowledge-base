package com.enterprise.kb.vector.controller;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.vector.config.VectorDeadLetterAsyncProperties;
import com.enterprise.kb.vector.dto.ManualRetryResult;
import com.enterprise.kb.vector.service.VectorDeadLetterAdminService;
import com.enterprise.kb.vector.service.VectorDeadLetterAsyncTaskAdapter;
import com.enterprise.kb.vector.service.VectorDeadLetterBatchService;
import com.enterprise.kb.vector.service.VectorDeadLetterCleanService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P6-12 N-03】人工补偿接口的信封语义：外层 code 必须承载业务成败。
 *
 * <p>修复前无论执行成功/失败都返回 {@code code=0}，失败信息只藏在
 * {@code data.success=false}，只判外层 code 的调用方会误判补偿成功。</p>
 */
@Tag("unit")
@DisplayName("P6-12 死信人工补偿返回信封语义")
class VectorDeadLetterControllerRetrySemanticsTest {

    private VectorDeadLetterAdminService adminService;

    private VectorDeadLetterController controller;

    @BeforeEach
    void setUp() {
        adminService = mock(VectorDeadLetterAdminService.class);
        controller = new VectorDeadLetterController(
                adminService,
                mock(VectorDeadLetterBatchService.class),
                mock(VectorDeadLetterCleanService.class),
                mock(VectorDeadLetterAsyncTaskAdapter.class),
                new VectorDeadLetterAsyncProperties());
    }

    @Test
    @DisplayName("TC-P612-N03-01 补偿成功：code=0、message=补偿任务执行成功、data.success=true")
    void successReturnsOkEnvelope() {
        ManualRetryResult success = ManualRetryResult.success(11L, 22L);
        when(adminService.retryOne(11L)).thenReturn(success);

        Result<ManualRetryResult> body = controller.retry(11L);

        assertThat(body.getCode()).isZero();
        assertThat(body.getMessage()).isEqualTo("补偿任务执行成功");
        assertThat(body.getData()).isSameAs(success);
        assertThat(body.getData().isSuccess()).isTrue();
    }

    @Test
    @DisplayName("TC-P612-N03-02 补偿执行失败：外层非 0，data 保留失败明细")
    void executionFailureReturnsBusinessErrorCode() {
        ManualRetryResult failed = ManualRetryResult.failed(
                11L, 22L, "重试失败：Milvus 不可用");
        when(adminService.retryOne(11L)).thenReturn(failed);

        Result<ManualRetryResult> body = controller.retry(11L);

        assertThat(body.getCode()).isEqualTo(ResultCode.SYSTEM_ERROR.getCode());
        assertThat(body.getCode()).isNotZero();
        assertThat(body.getMessage()).isEqualTo("补偿任务执行失败，请查看明细");
        assertThat(body.getData()).isSameAs(failed);
        assertThat(body.getData().isSuccess()).isFalse();
        assertThat(body.getData().getMessage()).contains("Milvus 不可用");
    }

    @Test
    @DisplayName("TC-P612-N03-03 限流拒绝：外层 10006，data 保留限流明细")
    void rateLimitedReturns10006WithDetail() {
        ManualRetryResult limited = ManualRetryResult.rateLimited(
                11L, 22L, "该知识库补偿请求过于频繁（kbId=7），请稍后再试");
        when(adminService.retryOne(11L)).thenReturn(limited);

        Result<ManualRetryResult> body = controller.retry(11L);

        assertThat(body.getCode()).isEqualTo(ErrorCode.RATE_LIMIT_EXCEEDED.code());
        assertThat(body.getMessage()).isEqualTo("补偿请求触发限流，请稍后重试");
        assertThat(body.getData()).isSameAs(limited);
        assertThat(body.getData().getMessage()).contains("kbId=7");
    }

    @Test
    @DisplayName("TC-P612-N03-04 未执行（非限流拦截）：外层非 0，避免误判成功")
    void notExecutedReturnsBusinessErrorCode() {
        ManualRetryResult rejected = ManualRetryResult.rejected(11L, 22L, "死信不存在");
        when(adminService.retryOne(11L)).thenReturn(rejected);

        Result<ManualRetryResult> body = controller.retry(11L);

        assertThat(body.getCode()).isEqualTo(ResultCode.SYSTEM_ERROR.getCode());
        assertThat(body.getMessage()).isEqualTo("补偿任务未执行，请查看明细");
        assertThat(body.getData()).isSameAs(rejected);
    }
}
