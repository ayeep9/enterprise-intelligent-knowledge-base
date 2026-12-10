package com.enterprise.kb.testkit;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.error.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-04】纯单元测试基类：不启动 Spring 上下文、不连接任何外部中间件。
 *
 * <p>提供与 E-01（统一错误码 / Result 结构）、E-02（traceId）对齐的断言助手，
 * 避免每个单元测试重复写 {@code body.getCode() == 20001} 之类的样板判断。</p>
 *
 * <p>使用约定：继承本类的测试必须打 {@code @Tag("unit")}；需要 Spring 上下文或
 * Redis/Milvus/MinIO/Nacos 的用例请改用 {@link IntegrationTestBase}。</p>
 */
public abstract class UnitTestBase {

    protected final Logger log = LoggerFactory.getLogger(getClass());

    @BeforeEach
    void logLayeringHint(TestInfo testInfo) {
        // 打印当前分层，便于排查"为什么某个用例没跑"（fast-test 只跑 unit）
        log.info("【E-04】unit 层执行 | class={} | method={}", getClass().getSimpleName(),
                testInfo.getDisplayName());
    }

    /** 断言统一返回体成功（code=0）。 */
    protected void assertSuccess(Result<?> body) {
        assertThat(body).as("Result 不能为空").isNotNull();
        assertThat(body.getCode()).as("业务码").isZero();
    }

    /** 断言统一返回体失败且业务码一致。 */
    protected void assertFailure(Result<?> body, ErrorCode expected) {
        assertThat(body).as("Result 不能为空").isNotNull();
        assertThat(expected).as("期望错误码不能为空").isNotNull();
        assertThat(body.getCode()).as("业务码").isEqualTo(expected.code());
        assertThat(body.getMessage()).as("错误文案").isEqualTo(expected.message());
    }

    /** 断言 traceId 已透传（E-02：缺失不允许为空串，统一用 "-" 兜底）。 */
    protected void assertTraceIdPresent(Result<?> body) {
        assertThat(body).isNotNull();
        assertThat(body.getTraceId()).as("traceId 不能为空").isNotBlank();
    }

    /** 断言列表只含期望元素（顺序敏感），用于脚本/命令清单这类小集合。 */
    protected void assertSameElements(List<String> actual, List<String> expected) {
        assertThat(actual).containsExactlyElementsOf(expected);
    }

    /** 便捷构造一个失败返回体，供断言助手自测与被测类调用。 */
    protected Result<Void> failureOf(ErrorCode errorCode, String detail, String path) {
        return Result.fail(errorCode, detail, path);
    }
}
