package com.enterprise.kb.audit.support;

import jakarta.servlet.ServletOutputStream;
import org.springframework.core.io.InputStreamSource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpEntity;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.io.Reader;

/**
 * 【P2-17】审计"响应体快照"的取值守卫。
 *
 * <p><b>它解决什么问题</b>：P2-15 的类级 {@code @AuditLog} 会对<b>所有</b>接口采集返回值快照，
 * 而文件下载接口返回的是 {@code ResponseEntity<InputStreamResource>}。
 * 快照采集走 Jackson 序列化，序列化过程会调用 {@code InputStreamResource#getInputStream()}，
 * 于是：</p>
 * <ol>
 *     <li>输入流被"提前读了一次"，随后 Spring 的消息转换器再读同一个流时直接抛
 *         {@code IllegalStateException: InputStream has already been read ...}，下载接口 500；</li>
 *     <li>快照记录本身也写不进去（序列化失败被忽略），等于白付了一次读取流的代价。</li>
 * </ol>
 *
 * <p>因此这里定义"哪些返回值<b>不该</b>被序列化"，在切面里统一拦下：
 * 流式、资源型、二进制、Servlet 输出流，以及 {@code HttpEntity}/{@code ResponseEntity} 包裹的上述类型
 * （需要先拆包 body 再判断，只看外层 {@code ResponseEntity} 是识别不出来的）。</p>
 *
 * <p>判定刻意基于<b>类型</b>而不是"试着序列化再看异常"：先读到流就已经造成副作用，
 * 事后补救没有意义。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class AuditPayloadSupport {

    /**
     * 工具类不允许实例化。
     */
    private AuditPayloadSupport() {
    }

    /**
     * 拆出 {@code HttpEntity}（含 {@code ResponseEntity}）里的 body。
     *
     * @param result 方法返回值
     * @return body；不是 {@code HttpEntity} 时原样返回
     */
    public static Object unwrapBody(Object result) {
        return result instanceof HttpEntity<?> entity ? entity.getBody() : result;
    }

    /**
     * 判断返回值是否"不可/不宜采集 body 快照"。
     *
     * <p>覆盖：{@link Resource}（含 {@code InputStreamResource}）、{@link InputStreamSource}、
     * 裸 {@link InputStream}/{@link Reader}、{@link StreamingResponseBody}、
     * {@link ResponseBodyEmitter}（含 {@code SseEmitter}）、{@link ServletOutputStream}、
     * 以及 {@code byte[]} 这类二进制大对象。</p>
     *
     * <p>{@code byte[]} 一并跳过的理由：它虽然不会"流被读两次"，但把整个导出内容
     * （CSV/Excel 可达数兆）写进审计表既无价值又会撑爆单行，与"快照只留关键字段"的取舍一致。</p>
     *
     * @param result 方法返回值（可为 null）
     * @return true 表示跳过 body 快照采集
     */
    public static boolean shouldSkipBodySnapshot(Object result) {
        if (result == null) {
            return false;
        }
        Object body = unwrapBody(result);
        if (body == null) {
            return false;
        }
        return body instanceof Resource
                || body instanceof InputStreamSource
                || body instanceof InputStream
                || body instanceof Reader
                || body instanceof StreamingResponseBody
                || body instanceof ResponseBodyEmitter
                || body instanceof ServletOutputStream
                || body instanceof byte[];
    }

    /**
     * 跳过 body 快照时写入 {@code after_snapshot} 的说明（保持 JSON 结构，便于前端展示）。
     *
     * <p>写一条说明而不是留空：运维在详情弹窗里看到空白会怀疑"审计没记全"，
     * 明确写出原因才能自证"是刻意跳过的"。</p>
     *
     * @param reason 原因标签
     * @return JSON 说明文本
     */
    public static String skippedMarker(String reason) {
        return "{\"snapshotSkipped\":\"" + reason + "\"}";
    }
}
