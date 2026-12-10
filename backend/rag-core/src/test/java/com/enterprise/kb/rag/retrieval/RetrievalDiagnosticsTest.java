package com.enterprise.kb.rag.retrieval;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P4-01】请求级检索元信息采集器。
 *
 * <p>用 ThreadLocal 而不是请求属性：编排器、provider 都在同一线程（或显式传播过的子线程）里跑，
 * 拿不到 {@code HttpServletRequest}；代价是<b>必须保证清理</b>，否则线程池复用会把上一个请求的
 * 元信息带给下一个请求（这类串数据在生产上极难复现）。因此这里专门锁"清理"与"线程隔离"两条。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalDiagnosticsTest {

    private final RetrievalDiagnostics diagnostics = new RetrievalDiagnostics();

    @AfterEach
    void tearDown() {
        diagnostics.clear();
    }

    @Test
    @DisplayName("TC-RD01 begin 后可按步写入，finishAndClear 一次性取走并清理")
    void collectsAndClears() {
        diagnostics.begin("MIX", List.of(11L, 12L));
        diagnostics.sourceCount("vector", 7);
        diagnostics.sourceCount("bm25", 3);
        diagnostics.fusion(FusionStrategy.RRF);
        diagnostics.score(0.2D, 0.83D);
        diagnostics.contextCount(5);
        diagnostics.degrade("vector:熔断打开");

        RetrievalDiagnostics.Snapshot snapshot = diagnostics.finishAndClear();

        assertThat(snapshot).isNotNull();
        assertThat(snapshot.strategy()).isEqualTo(RetrievalStrategy.MIX);
        assertThat(snapshot.authorizedScope()).containsExactly(11L, 12L);
        assertThat(snapshot.sourceCounts()).containsEntry("vector", 7).containsEntry("bm25", 3);
        assertThat(snapshot.fusion()).isEqualTo(FusionStrategy.RRF);
        assertThat(snapshot.threshold()).isEqualTo(0.2D);
        assertThat(snapshot.peakScore()).isEqualTo(0.83D);
        assertThat(snapshot.contextCount()).isEqualTo(5);
        assertThat(snapshot.degraded()).isTrue();
        assertThat(snapshot.degradedReason()).contains("vector");
        // 取走即清理
        assertThat(diagnostics.peek()).isNull();
        assertThat(diagnostics.finishAndClear()).isNull();
    }

    @Test
    @DisplayName("TC-RD02 未 begin 时写入是安全的空操作（不打点也不抛）")
    void writesWithoutBeginAreNoOps() {
        diagnostics.sourceCount("vector", 1);
        diagnostics.fusion(FusionStrategy.WEIGHT_SUM);
        diagnostics.score(0.5D, 0.9D);
        diagnostics.contextCount(2);
        diagnostics.degrade("x");

        assertThat(diagnostics.peek()).isNull();
    }

    @Test
    @DisplayName("TC-RD03 非法策略串不会让采集器崩，回落 AUTO")
    void illegalStrategyFallsBackToAuto() {
        diagnostics.begin("bogus", List.of());
        RetrievalDiagnostics.Snapshot snapshot = diagnostics.finishAndClear();
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.strategy()).isEqualTo(RetrievalStrategy.AUTO);
        assertThat(snapshot.authorizedScope()).isEmpty();
    }

    @Test
    @DisplayName("TC-RD04 线程隔离：子线程看不到父线程的采集器（不跨线程串数据）")
    void isThreadIsolated() throws Exception {
        diagnostics.begin("VECTOR_ONLY", List.of(1L));
        AtomicReference<RetrievalDiagnostics.Snapshot> child = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            child.set(diagnostics.peek());
            latch.countDown();
        }, "p401-diagnostics-test");
        worker.start();
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(child.get()).isNull();
        assertThat(diagnostics.peek()).isNotNull();
        diagnostics.clear();
    }

    @Test
    @DisplayName("TC-RD05 toView 字段名固定（前端与预热报表按这些 key 取值）")
    void toViewUsesStableKeys() {
        diagnostics.begin("BM25_ONLY", List.of(5L));
        diagnostics.sourceCount("bm25", 4);
        diagnostics.fusion(FusionStrategy.WEIGHT_SUM);
        diagnostics.score(0.3D, 0.66D);
        diagnostics.contextCount(4);

        var view = diagnostics.finishAndClear().toView();

        assertThat(view).containsKeys("strategy", "sources", "fusion", "threshold",
                "peakScore", "contextCount", "degraded", "degradedReason");
        assertThat(view.get("strategy")).isEqualTo("BM25_ONLY");
        assertThat(view.get("fusion")).isEqualTo("WEIGHT_SUM");
        assertThat(view.get("contextCount")).isEqualTo(4);
        assertThat(view.get("degraded")).isEqualTo(false);
    }
}
