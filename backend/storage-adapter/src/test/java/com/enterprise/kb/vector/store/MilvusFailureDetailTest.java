package com.enterprise.kb.vector.store;

import io.milvus.param.R;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-11 N-01】对外 detail 脱敏用例。
 *
 * <p>锁三件事：连通性故障只回业务短文案；原始 gRPC/Netty 栈只进日志与 span；
 * 非连通性失败保留可读首行（不误伤业务排障信息）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-11 N-01 Milvus 故障 detail 脱敏")
class MilvusFailureDetailTest {

    private static final String RAW_STACK = "DEADLINE_EXCEEDED: CallOptions deadline exceeded after 9.99s. "
            + "[closed=[], open=[[wait_for_ready, Last Pick Failure=Status{code=UNAVAILABLE, "
            + "description=io exception, cause=io.grpc.netty.shaded.io.netty.channel.AbstractChannel$AnnotatedConnectException: "
            + "Connection refused: /127.0.0.1:19532}]]]\r\nCaused by: java.net.ConnectException: Connection refused\r\n"
            + "\tat java.base/sun.nio.ch.Net.pollConnect(Native Method)";

    private MilvusClientProvider provider;

    private MilvusVectorStore store;

    private com.enterprise.kb.common.tracing.SpanHelper spanHelper;

    @BeforeEach
    void setUp() {
        provider = mock(MilvusClientProvider.class);
        store = new MilvusVectorStore(provider,
                new com.enterprise.kb.vector.config.MilvusProperties(),
                new com.enterprise.kb.vector.config.EmbeddingProperties());
        spanHelper = mock(com.enterprise.kb.common.tracing.SpanHelper.class);
        ReflectionTestUtils.setField(store, "spanHelper", spanHelper);
    }

    @Test
    @DisplayName("TC-P611-N01-01 连通性描述识别：gRPC/Netty 关键词命中")
    void connectivityMarkers() {
        assertThat(MilvusFailureSanitizer.isConnectivity(RAW_STACK)).isTrue();
        assertThat(MilvusFailureSanitizer.isConnectivity("Connection refused")).isTrue();
        assertThat(MilvusFailureSanitizer.isConnectivity("参数非法：dimension mismatch")).isFalse();
        assertThat(MilvusFailureSanitizer.isConnectivity(null)).isFalse();
    }

    @Test
    @DisplayName("TC-P611-N01-02 连通性故障统一短文案，不含任何堆栈片段")
    void connectivityDetailIsBusinessText() {
        String detail = MilvusFailureSanitizer.detailFor("向量检索", RAW_STACK);
        assertThat(detail).isEqualTo(MilvusFailureSanitizer.BUSINESS_DETAIL);
        assertThat(detail).doesNotContain("gRPC", "Netty", "Connection refused", "at java.base");
    }

    @Test
    @DisplayName("TC-P611-N01-03 非连通性失败保留首行并截断，不误伤业务排障信息")
    void nonConnectivityKeepsFirstLineTruncated() {
        String longLine = "向量检索失败：" + "x".repeat(500);
        String detail = MilvusFailureSanitizer.detailFor("向量检索", longLine);
        assertThat(detail).startsWith("向量检索失败：");
        assertThat(detail).hasSizeLessThanOrEqualTo(MilvusFailureSanitizer.MAX_DETAIL + 3);
        assertThat(detail).endsWith("...");
        assertThat(MilvusFailureSanitizer.detailFor("向量检索", "第一行\n第二行")).isEqualTo("向量检索失败：第一行");
    }

    @Test
    @DisplayName("TC-P611-N01-04 响应体失败：抛出的 detail 为短文案，markFailure 不带原始栈")
    void responseFailureDetailIsSanitized() {
        RuntimeException cause = new RuntimeException(RAW_STACK);
        R<Object> response = R.failed(cause);
        when(provider.isProxyNotReady(cause)).thenReturn(false);
        when(provider.isStaleClientError(cause)).thenReturn(false);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(store, "checkSuccess", response, "向量检索"))
                .isInstanceOf(VectorStoreException.class)
                .satisfies(ex -> {
                    VectorStoreException biz = (VectorStoreException) ex;
                    assertThat(biz.getErrorCode().code()).isEqualTo(50002);
                    assertThat(biz.getDetail()).isEqualTo(MilvusFailureSanitizer.BUSINESS_DETAIL);
                });

        verify(provider).markFailure(contains(MilvusFailureSanitizer.BUSINESS_DETAIL));
        verify(spanHelper).tag(any(), eq("error_raw_stack"), eq("true"));
    }
}
