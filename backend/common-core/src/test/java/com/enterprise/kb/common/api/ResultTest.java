package com.enterprise.kb.common.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 统一响应体单元测试（纯逻辑，不启动 Spring 容器）。
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class ResultTest {

    @Test
    @DisplayName("ok() 无数据时应返回成功码 0 且 data 为 null")
    void okWithoutData() {
        Result<Void> result = Result.ok();

        assertThat(result.getCode()).isZero();
        assertThat(result.getMessage()).isEqualTo("成功");
        assertThat(result.getData()).isNull();
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTimestamp()).isPositive();
    }

    @Test
    @DisplayName("ok(data) 应携带业务数据")
    void okWithData() {
        Result<String> result = Result.ok("知识库内容");

        assertThat(result.getCode()).isZero();
        assertThat(result.getData()).isEqualTo("知识库内容");
        assertThat(result.isSuccess()).isTrue();
    }

    @Test
    @DisplayName("ok(message, data) 应使用自定义提示语")
    void okWithCustomMessage() {
        Result<Integer> result = Result.ok("回显成功", 100);

        assertThat(result.getMessage()).isEqualTo("回显成功");
        assertThat(result.getData()).isEqualTo(100);
    }

    @Test
    @DisplayName("fail(ResultCode) 应返回预定义错误码与提示语")
    void failWithResultCode() {
        Result<Void> result = Result.fail(ResultCode.PARAM_ERROR);

        assertThat(result.getCode()).isEqualTo(10001);
        assertThat(result.getMessage()).isEqualTo("参数校验失败");
        assertThat(result.getData()).isNull();
        assertThat(result.isSuccess()).isFalse();
    }

    @Test
    @DisplayName("fail(code, message) 应支持自定义错误码")
    void failWithCustomCode() {
        Result<Void> result = Result.fail(30001, "知识库不存在");

        assertThat(result.getCode()).isEqualTo(30001);
        assertThat(result.getMessage()).isEqualTo("知识库不存在");
        assertThat(result.isSuccess()).isFalse();
    }
}
