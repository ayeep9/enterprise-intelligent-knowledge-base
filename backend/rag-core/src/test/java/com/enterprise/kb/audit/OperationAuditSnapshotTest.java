package com.enterprise.kb.audit;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.audit.aspect.OperationAuditAspect;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.audit.support.AuditPayloadSupport;
import com.enterprise.kb.audit.support.AuditSnapshotSupport;
import com.enterprise.kb.audit.support.AuditSubjectResolver;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-17】审计切面"响应体安全"单元测试（问题 A）。
 *
 * <p><b>缺陷背景</b>：文件下载接口返回 {@code ResponseEntity<InputStreamResource>}，
 * P2-15 的类级 {@code @AuditLog} 会对返回值做 Jackson 快照，序列化过程读取了输入流，
 * 导致 Spring 随后写响应时抛
 * {@code IllegalStateException: InputStream has already been read ...}，下载接口直接 500。</p>
 *
 * <p>本类用真实反射注解 + Mockito 替身覆盖三件事：</p>
 * <ol>
 *     <li>类型识别：{@link AuditPayloadSupport} 对资源/流式/二进制返回值的判定矩阵；</li>
 *     <li>切面行为：流式返回值不采集 body 快照，<b>且流没有被读过</b>（可完整读出原文）；</li>
 *     <li>兼容性：普通返回值仍照常写 JSON 快照；接口级 {@code snapshot=false} 关闭快照
 *         但保留入参、耗时、结果等其余审计信息。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-17：审计切面（响应体安全 + 快照开关）")
@org.junit.jupiter.api.Tag("unit")
class OperationAuditSnapshotTest {

    private final OperationAuditService auditService = mock(OperationAuditService.class);
    private final AuditSnapshotSupport snapshotSupport = mock(AuditSnapshotSupport.class);
    private final OperationAuditAspect aspect = new OperationAuditAspect(auditService, snapshotSupport,
            // 【P2-20】业务维度提取器（本类用例不校验 kbId/docId，用轻量替身即可）
            new AuditSubjectResolver(mock(KbDocumentMapper.class)), new ObjectMapper());

    /** 承载三种注解写法的样例控制器（必须是真实实例，注解解析才走真实反射路径） */
    static class SampleController {

        /** ① 流式下载：返回资源型响应 */
        @AuditLog(module = "DOCUMENT", action = "GET_DOWNLOAD", snapshotType = "DOCUMENT", targetIdIndex = 0)
        public ResponseEntity<InputStreamResource> stream(Long id) {
            throw new UnsupportedOperationException("由替身提供返回值");
        }

        /** ② 显式关闭快照：仍记录操作事实 */
        @AuditLog(module = "DOCUMENT", action = "EXPORT", snapshotType = "DOCUMENT",
                targetIdIndex = 0, snapshot = false)
        public Result<Void> noSnapshot(Long id) {
            throw new UnsupportedOperationException("由替身提供返回值");
        }

        /** ③ 普通接口：快照行为保持 P2-14/P2-15 原样 */
        @AuditLog(module = "DOCUMENT", action = "GET_DETAIL", snapshotType = "DOCUMENT", targetIdIndex = 0)
        public Result<String> normal(Long id) {
            throw new UnsupportedOperationException("由替身提供返回值");
        }
    }

    // ==================================================================
    // 1) 类型识别矩阵
    // ==================================================================

    @Test
    @DisplayName("TC-A1：资源/流式/二进制返回值应跳过 body 快照，普通返回值不受影响")
    void shouldDetectNonSerializableBody() {
        InputStream stream = new ByteArrayInputStream("内容".getBytes(StandardCharsets.UTF_8));

        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(new InputStreamResource(stream)))
                .as("InputStreamResource 是下载接口的返回值类型").isTrue();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(ResponseEntity.ok(new InputStreamResource(stream))))
                .as("ResponseEntity 包裹时必须拆包 body 再判断").isTrue();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(ResponseEntity.ok(new ByteArrayResource(new byte[]{1}))))
                .isTrue();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(new byte[]{1, 2, 3}))
                .as("二进制大对象同样跳过：避免把整份导出内容写进审计表").isTrue();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(ResponseEntity.ok(new byte[]{1, 2, 3}))).isTrue();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot((StreamingResponseBody) out -> { })).isTrue();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(stream)).isTrue();

        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(null)).isFalse();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(Result.ok("普通响应"))).isFalse();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(ResponseEntity.ok("文本响应")))
                .as("普通字符串响应仍应采集快照（保持原有行为）").isFalse();
        assertThat(AuditPayloadSupport.shouldSkipBodySnapshot(Map.of("k", "v"))).isFalse();
    }

    // ==================================================================
    // 2) 切面：流式返回值不读流、仍写审计
    // ==================================================================

    @Test
    @DisplayName("TC-A2：下载类接口的响应流不被读取，审计仍记录结果/耗时/前快照")
    void streamingResponseShouldNotBeConsumed() throws Throwable {
        String content = "代理下载验证：年假需提前三个工作日申请。";
        InputStreamResource resource =
                new InputStreamResource(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        ResponseEntity<InputStreamResource> response = ResponseEntity.ok(resource);
        when(snapshotSupport.snapshot("DOCUMENT", 1L)).thenReturn("{\"id\":1,\"fileName\":\"代理下载.txt\"}");

        Object returned = aspect.around(joinPoint("stream", 1L, response));

        // 业务返回值原样返回，且流没有被审计快照"提前读掉"
        assertThat(returned).isSameAs(response);
        byte[] actual = resource.getInputStream().readAllBytes();
        assertThat(new String(actual, StandardCharsets.UTF_8))
                .as("审计不应读取响应流，流必须仍可完整读出（这正是 P2-17 的修复点）")
                .isEqualTo(content);

        AuditRecordContext context = captureContext();
        assertThat(context.getResult()).isEqualTo("SUCCESS");
        assertThat(context.getAfterSnapshot())
                .as("流式响应不采集 body 快照，改为写入可自证的跳过标记")
                .contains("snapshotSkipped");
        assertThat(context.getBeforeSnapshot())
                .as("执行前快照与入参摘要照常保留")
                .contains("fileName").contains("args=");
        assertThat(context.getDurationMs()).as("耗时照常记录").isNotNull();
        assertThat(context.getModule()).isEqualTo("DOCUMENT");
        assertThat(context.getAction()).isEqualTo("GET_DOWNLOAD");
        assertThat(context.getTargetId()).isEqualTo(1L);
    }

    // ==================================================================
    // 3) 切面：接口级快照开关
    // ==================================================================

    @Test
    @DisplayName("TC-A3：snapshot=false 的接口不采集任何快照，但仍保留入参/结果/耗时")
    void snapshotSwitchShouldDisableSnapshotsOnly() throws Throwable {
        Result<Void> result = Result.ok();

        Object returned = aspect.around(joinPoint("noSnapshot", 1L, result));

        assertThat(returned).isSameAs(result);
        verify(snapshotSupport, times(0)).snapshot(anyString(), any());

        AuditRecordContext context = captureContext();
        assertThat(context.getAfterSnapshot()).as("显式关闭时不写任何快照").isNull();
        assertThat(context.getBeforeSnapshot())
                .as("对象快照被关闭，但入参摘要必须保留（操作事实不能丢）")
                .doesNotContain("fileName")
                .isEqualTo("[1]");
        assertThat(context.getResult()).isEqualTo("SUCCESS");
        assertThat(context.getDurationMs()).isNotNull();
        assertThat(context.getModule()).isEqualTo("DOCUMENT");
        assertThat(context.getAction()).isEqualTo("EXPORT");
    }

    // ==================================================================
    // 4) 兼容性：普通返回值行为不变
    // ==================================================================

    @Test
    @DisplayName("TC-A4：普通接口的返回值快照与执行前快照行为保持不变")
    void normalResponseShouldKeepPreviousBehaviour() throws Throwable {
        Result<String> result = Result.ok("明细");
        when(snapshotSupport.snapshot("DOCUMENT", 1L)).thenReturn("{\"id\":1,\"status\":2}");

        aspect.around(joinPoint("normal", 1L, result));

        AuditRecordContext context = captureContext();
        assertThat(context.getBeforeSnapshot()).contains("\"status\":2").contains("args=");
        assertThat(context.getAfterSnapshot())
                .as("非流式返回值仍按原逻辑序列化为 JSON")
                .contains("\"code\"").contains("明细");
        assertThat(context.getResult()).isEqualTo("SUCCESS");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 构造一个绑定到真实注解方法的连接点替身。
     *
     * @param method 样例控制器上的方法名
     * @param id     首个入参（业务对象ID）
     * @param result {@code proceed()} 的返回值
     * @return 连接点替身
     * @throws Throwable 反射或 Mockito 桩失败
     */
    private ProceedingJoinPoint joinPoint(String method, Long id, Object result) throws Throwable {
        Method target = SampleController.class.getMethod(method, Long.class);
        MethodSignature signature = mock(MethodSignature.class);
        when(signature.getMethod()).thenReturn(target);

        ProceedingJoinPoint joinPoint = mock(ProceedingJoinPoint.class);
        when(joinPoint.getSignature()).thenReturn(signature);
        // 真实目标实例：切面用它解析类级注解（与 Spring AOP 的 getTarget() 语义一致）
        when(joinPoint.getTarget()).thenReturn(new SampleController());
        when(joinPoint.getArgs()).thenReturn(new Object[]{id});
        when(joinPoint.proceed()).thenReturn(result);
        return joinPoint;
    }

    /**
     * 取出切面异步落库时传入的审计上下文。
     *
     * @return 审计上下文
     */
    private AuditRecordContext captureContext() {
        ArgumentCaptor<AuditRecordContext> captor = ArgumentCaptor.forClass(AuditRecordContext.class);
        verify(auditService).recordAsync(captor.capture());
        return captor.getValue();
    }
}
