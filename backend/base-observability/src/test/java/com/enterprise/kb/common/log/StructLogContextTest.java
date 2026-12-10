package com.enterprise.kb.common.log;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-10】日志上下文测试。
 *
 * <p>Servlet 线程是池化的：上下文漏清一次就会把上一个请求的 path/userId 带给下一个请求，
 * 因此这里必须钉住"清理"和"线程隔离"两条。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-10 结构化日志上下文")
class StructLogContextTest {

    @AfterEach
    void tearDown() {
        StructLogContext.clear();
    }

    @Test
    @DisplayName("TC-SC01 begin 后可读到 path / ip / userId，clear 后为空")
    void beginAndClear() {
        StructLogContext.begin("/api/rag/query", "10.0.0.1", "7");

        StructLogContext context = StructLogContext.current();
        assertThat(context).isNotNull();
        assertThat(context.getPath()).isEqualTo("/api/rag/query");
        assertThat(context.getIp()).isEqualTo("10.0.0.1");
        assertThat(context.getUserId()).isEqualTo("7");

        StructLogContext.clear();
        assertThat(StructLogContext.current()).isNull();
    }

    @Test
    @DisplayName("TC-SC02 嵌套 begin 复用同一实例，外层值不被内层空值覆盖")
    void nestedBeginReusesInstance() {
        StructLogContext outer = StructLogContext.begin("/outer", "1.1.1.1", "1");
        StructLogContext inner = StructLogContext.begin(null, null, null);

        assertThat(inner).isSameAs(outer);
        assertThat(inner.getPath()).isEqualTo("/outer");
        assertThat(inner.getUserId()).isEqualTo("1");
    }

    @Test
    @DisplayName("TC-SC03 put 累积 extra，null 值被忽略")
    void putAccumulatesExtra() {
        StructLogContext context = StructLogContext.begin("/p", null, null);
        context.put("a", 1).put("b", null).put(null, "x");

        assertThat(context.getExtra()).containsOnlyKeys("a");
    }

    @Test
    @DisplayName("TC-SC04 线程隔离：主线程上下文不会被其它线程看到")
    void threadIsolation() throws Exception {
        StructLogContext.begin("/main", "127.0.0.1", "1");
        AtomicReference<StructLogContext> other = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);

        Thread worker = new Thread(() -> {
            other.set(StructLogContext.current());
            latch.countDown();
        });
        worker.start();
        latch.await();

        assertThat(other.get()).isNull();
        assertThat(StructLogContext.current()).isNotNull();
    }

    @Test
    @DisplayName("TC-SC05 清理后线程再次使用时不会带上前一次请求的残留")
    void clearPreventsLeakOnThreadReuse() {
        StructLogContext.begin("/first", "1.1.1.1", "1");
        StructLogContext.clear();

        StructLogContext.begin("/second", "2.2.2.2", "2");

        assertThat(StructLogContext.current().getPath()).isEqualTo("/second");
        assertThat(StructLogContext.current().getUserId()).isEqualTo("2");
    }
}
