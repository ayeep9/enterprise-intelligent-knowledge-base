package com.enterprise.kb.vector.controller;

import com.enterprise.kb.common.api.Result;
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
 * 【P6-08 D22】人工补偿被按库限流拒绝时，对外必须是业务错误码而不是 code=0。
 *
 * <p>原实现统一返回 {@code Result.ok(ManualRetryResult.rejected(...))}，
 * 调用方只判 HTTP/code 时会把"被限流拒绝"当成"受理成功"，进而误报补偿完成。</p>
 */
@Tag("unit")
@DisplayName("P6-08 死信人工补偿限流返回码")
class VectorDeadLetterControllerRateLimitTest {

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
    @DisplayName("TC-P608-C1 按库限流拒绝返回 10006，不再返回成功结构")
    void rateLimitedRetryReturnsBusinessErrorCode() {
        ManualRetryResult limited = ManualRetryResult.rateLimited(
                5L, 88L, "该知识库补偿请求过于频繁（kbId=7），请稍后再试");
        when(adminService.retryOne(5L)).thenReturn(limited);

        Result<ManualRetryResult> result = controller.retry(5L);

        assertThat(result.getCode()).isEqualTo(ErrorCode.RATE_LIMIT_EXCEEDED.code());
        assertThat(result.getMessage()).isEqualTo("补偿请求触发限流，请稍后重试");
        assertThat(result.getData()).isSameAs(limited);
    }

    @Test
    @DisplayName("TC-P608-C2 正常补偿仍返回 code=0 并携带执行结果")
    void normalRetryStillReturnsOk() {
        ManualRetryResult success = ManualRetryResult.success(5L, 88L);
        when(adminService.retryOne(5L)).thenReturn(success);

        Result<ManualRetryResult> result = controller.retry(5L);

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).isSameAs(success);
    }
}
