package com.enterprise.kb.common.error;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-03 任务 4.3】错误码文案收口用例：50002 的文案不能再让人以为"进程已经死了"。
 *
 * <p>T-001 实测时，Milvus 停机后接口返回 50002，文案是"必需依赖不可用，服务启动已中止"，
 * 值班同事第一反应是去重启进程——但进程好好活着，只是依赖暂时不可达。
 * 现在这个码同时服务启动期预检与运行期依赖故障，文案必须中性、可重试。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-03 错误码文案收口")
class ErrorCodeTest {

    @Test
    @DisplayName("TC-P603-E1 50002 文案中性且可重试，HTTP 状态仍为 503")
    void dependencyUnavailableMessageIsNeutral() {
        ErrorCode code = ErrorCode.DEPENDENCY_UNAVAILABLE;

        assertThat(code.code()).isEqualTo(50002);
        assertThat(code.message())
                .as("启动期预检与运行期依赖故障共用此码，文案不能断言进程已死")
                .isEqualTo("依赖服务不可用，请稍后重试")
                .doesNotContain("启动已中止");
        assertThat(code.httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(code.retryable()).isTrue();
    }

    @Test
    @DisplayName("TC-P603-E2 50001 超时码不动：与 50002 的语义边界保持清晰")
    void timeoutCodeUnchanged() {
        assertThat(ErrorCode.DEPENDENCY_TIMEOUT.code()).isEqualTo(50001);
        assertThat(ErrorCode.DEPENDENCY_TIMEOUT.retryable()).isTrue();
    }

    @Test
    @DisplayName("TC-P603-E3 依赖类错误码各只有一个声明：文案收口后不会出现两个 50002")
    void dependencyCodesDeclaredOnce() {
        // 注意：本项目按 HTTP 语义复用了若干码（如 10002/10006 有多个业务文案），
        // 所以不能断言"全枚举不重复"；这里只锁定本次收口的两个依赖码唯一。
        long unavailable = Arrays.stream(ErrorCode.values())
                .filter(code -> code.code() == 50002).count();
        long timeout = Arrays.stream(ErrorCode.values())
                .filter(code -> code.code() == 50001).count();

        assertThat(unavailable).isEqualTo(1L);
        assertThat(timeout).isEqualTo(1L);
    }
}
