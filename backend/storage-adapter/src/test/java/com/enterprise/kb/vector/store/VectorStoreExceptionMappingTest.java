package com.enterprise.kb.vector.store;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-08 D21】Milvus 返回体失败统一映射为 50002（DEPENDENCY_UNAVAILABLE），
 * 与冷却期快速失败同一出口，前端只需要一套"依赖不可用"分支。
 */
@Tag("unit")
@DisplayName("P6-08 Milvus 返回体失败错误码收敛")
class VectorStoreExceptionMappingTest {

    @Test
    @DisplayName("TC-P608-S1 VectorStoreException 即 BizException，code=50002，原始原因保留在 detail")
    void mapsToDependencyUnavailable() {
        VectorStoreException ex = new VectorStoreException("向量检索失败：Milvus 无响应");

        assertThat(ex).isInstanceOf(BizException.class);
        assertThat(ex.getErrorCode().code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE.code());
        assertThat(ex.getMessage()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE.message());
        assertThat(ex.getDetail()).contains("向量检索失败：Milvus 无响应");
    }

    @Test
    @DisplayName("TC-P608-S2 带 cause 的失败同样映射 50002，且 cause 不丢")
    void keepsCause() {
        IllegalStateException cause = new IllegalStateException("boom");
        VectorStoreException ex = new VectorStoreException("写入失败", cause);

        assertThat(ex.getErrorCode().code()).isEqualTo(50002);
        assertThat(ex.getCause()).isSameAs(cause);
        assertThat(ex.getDetail()).contains("写入失败");
    }
}
