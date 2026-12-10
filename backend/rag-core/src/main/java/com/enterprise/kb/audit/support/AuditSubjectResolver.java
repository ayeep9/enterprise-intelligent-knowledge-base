package com.enterprise.kb.audit.support;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * 【P2-20】审计"业务维度"（kbId / docId）自动提取器。
 *
 * <p><b>它解决什么问题</b>：审计日志原先只记 {@code targetId}（被操作对象），
 * 想查"某个知识库发生过什么"、"某个文档被谁删了"只能靠 targetId 猜。
 * 本组件在切面采集阶段自动从<b>请求参数 / 方法入参 / 返回值 / 请求 URI</b> 中提取
 * 知识库ID与文档ID，写入审计记录的冗余列（{@code kb_id} / {@code doc_id}）。</p>
 *
 * <p><b>提取优先级</b>（先到先得，后续步骤只填补仍为空的那一项）：</p>
 * <ol>
 *     <li><b>方法入参的显式字段</b>：入参对象（DTO / Map / record）上有 {@code kbId} / {@code docId}
 *         属性时直接采用——这是最准确的信号，例如上传接口的 {@code UploadCheckRequest.kbId}；</li>
 *     <li><b>返回值的显式字段</b>：接口返回体里的 {@code kbId} / {@code docId}
 *         （自动拆 {@code Result.data} 包装）；并按类名推断"对象自身 id"的归属——
 *         同时具备 {@code id} 与 {@code kbId} 且类名含 {@code Document} 时把 {@code id} 视为 docId，
 *         类名含 {@code KnowledgeBase} / {@code Kb} / {@code Doc} 时把 {@code id} 视为 kbId/docId
 *         （覆盖"新建文档/新建知识库"这类由服务端生成ID、返回值才带ID的场景）；</li>
 *     <li><b>HTTP 请求参数名与路径变量</b>：显式的 {@code kbId} / {@code docId} 请求参数或路径变量优先；
 *         否则按 URI 前缀判定 {@code /api/documents/**、/api/doc/**} → docId，
 *         {@code /api/knowledge-bases/**、/api/kb/**} → kbId；</li>
 *     <li><b>标注声明的对象类型兜底</b>：{@code snapshotType = KB} 时 {@code kbId = targetId}，
 *         {@code snapshotType = DOCUMENT} 时 {@code docId = targetId}；</li>
 *     <li><b>按文档反查知识库</b>：docId 已知而 kbId 未知时，回查 {@code kb_document}
 *         （含已逻辑删除的行，保证"删除文档"这条审计也能落到知识库维度）。</li>
 * </ol>
 *
 * <p><b>三条不变量</b>：</p>
 * <ol>
 *     <li><b>绝不抛异常</b>：任何一步失败都只记 debug 日志并返回已提取到的部分，
 *         提取不到就是 null——审计采集永远不能影响主业务流程；</li>
 *     <li><b>绝不读取流式响应体</b>：结果扫描前先用 {@link AuditPayloadSupport} 判断，
 *         遇到 {@code Resource}/流式/二进制直接跳过（P2-17 的教训：反射取属性会消费输入流）；</li>
 *     <li><b>不猜业务语义</b>：拿不到就留 NULL。例如"向量死信重试"的入参是死信ID，
 *         接口返回值里带 docId 就填 docId，不带就留 NULL——不靠ID大小或顺序去猜归属。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditSubjectResolver {

    /** 属性读取的最大层级（Result → data → ...，防止异常结构导致深递归） */
    private static final int MAX_UNWRAP_DEPTH = 3;

    private final KbDocumentMapper documentMapper;

    /**
     * 解析审计业务维度。
     *
     * @param auditLog 审计注解（提供 snapshotType）
     * @param args     方法入参（可空）
     * @param result   方法返回值（失败路径传 null）
     * @param targetId 注解声明的业务对象ID（可空）
     * @return 业务维度；均未提取到时各项为 null
     */
    public AuditSubject resolve(AuditLog auditLog, Object[] args, Object result, Long targetId) {
        Long kbId = null;
        Long docId = null;
        try {
            // 1) 入参显式字段
            if (args != null) {
                for (Object arg : args) {
                    kbId = firstNonNull(kbId, readSubjectId(arg, "kbId"));
                    docId = firstNonNull(docId, readSubjectId(arg, "docId"));
                }
            }
            // 2) 返回值显式字段 + 类名推断
            if (result != null && !AuditPayloadSupport.shouldSkipBodySnapshot(result)) {
                Object payload = unwrap(result);
                kbId = firstNonNull(kbId, readSubjectId(payload, "kbId"));
                docId = firstNonNull(docId, readSubjectId(payload, "docId"));
                Inferred inferred = inferFromClass(payload);
                kbId = firstNonNull(kbId, inferred.kbId());
                docId = firstNonNull(docId, inferred.docId());
            }
            // 3) HTTP 请求参数名 / 路径变量 / URI 前缀
            HttpServletRequest request = currentRequest();
            if (request != null) {
                kbId = firstNonNull(kbId, toLong(request.getParameter("kbId")));
                docId = firstNonNull(docId, toLong(request.getParameter("docId")));
                kbId = firstNonNull(kbId, pathVariableId(request, "kbId"));
                docId = firstNonNull(docId, pathVariableId(request, "docId"));
                Long uriId = pathVariableId(request, "id");
                if (uriId != null) {
                    if (isDocumentUri(request.getRequestURI())) {
                        docId = firstNonNull(docId, uriId);
                    } else if (isKnowledgeBaseUri(request.getRequestURI())) {
                        kbId = firstNonNull(kbId, uriId);
                    }
                }
            }
            // 4) snapshotType + targetId 兜底
            if (targetId != null && auditLog != null) {
                String type = auditLog.snapshotType();
                if ("KB".equalsIgnoreCase(type)) {
                    kbId = firstNonNull(kbId, targetId);
                } else if ("DOCUMENT".equalsIgnoreCase(type)) {
                    docId = firstNonNull(docId, targetId);
                }
            }
            // 5) docId → kbId 反查（含已逻辑删除的文档：删除动作同样要落到知识库维度）
            if (kbId == null && docId != null) {
                kbId = lookupKbIdByDocument(docId);
            }
        } catch (Exception ex) {
            // 提取失败不阻断业务：留 NULL 即可
            log.debug("审计业务维度提取失败（忽略，字段留空） | 原因={}", ex.getMessage());
        }
        return new AuditSubject(kbId, docId);
    }

    /**
     * 按文档ID反查知识库ID（含已逻辑删除的文档）。
     *
     * @param docId 文档ID
     * @return 知识库ID；查不到或异常时返回 null
     */
    private Long lookupKbIdByDocument(Long docId) {
        try {
            KbDocument document = documentMapper.selectById(docId);
            if (document == null) {
                document = documentMapper.selectDeletedById(docId);
            }
            return document == null ? null : document.getKbId();
        } catch (Exception ex) {
            log.debug("审计业务维度：按文档反查知识库失败（忽略） | docId={} | 原因={}", docId, ex.getMessage());
            return null;
        }
    }

    /**
     * 按类名推断"对象自身 id"的归属（服务端生成ID的场景）。
     *
     * @param payload 已拆包的对象
     * @return 推断结果
     */
    private Inferred inferFromClass(Object payload) {
        if (payload == null) {
            return Inferred.EMPTY;
        }
        Long id = readSubjectId(payload, "id");
        if (id == null) {
            return Inferred.EMPTY;
        }
        String name = payload.getClass().getSimpleName();
        boolean documentLike = name.contains("Document") || name.startsWith("Doc");
        boolean knowledgeBaseLike = name.contains("KnowledgeBase") || name.startsWith("Kb");
        if (documentLike) {
            return new Inferred(null, id);
        }
        if (knowledgeBaseLike) {
            return new Inferred(id, null);
        }
        return Inferred.EMPTY;
    }

    /**
     * 从对象上读取可转为长整型的属性（支持 Map 键、{@code getXxx()} 与 record 的 {@code xxx()}）。
     *
     * @param source   源对象（可为 null）
     * @param property 属性名
     * @return 属性值；不存在、非数字或异常时返回 null
     */
    private Long readSubjectId(Object source, String property) {
        Object value = readProperty(source, property);
        return toLong(value);
    }

    /**
     * 读取对象属性（Map / getter / record 访问器）。
     *
     * @param source   源对象
     * @param property 属性名
     * @return 属性值；读不到时返回 null
     */
    private Object readProperty(Object source, String property) {
        if (source == null || property == null) {
            return null;
        }
        try {
            if (source instanceof Map<?, ?> map) {
                Object value = map.get(property);
                if (value == null) {
                    // 兼容下划线键（如 jdbc 结果集）
                    value = map.get(property.replaceAll("([A-Z])", "_$1").toLowerCase());
                }
                return value;
            }
            String capitalized = Character.toUpperCase(property.charAt(0)) + property.substring(1);
            for (String methodName : new String[]{"get" + capitalized, property}) {
                try {
                    Method method = source.getClass().getMethod(methodName);
                    if (method.getParameterCount() == 0 && method.getReturnType() != void.class) {
                        return method.invoke(source);
                    }
                } catch (NoSuchMethodException ignored) {
                    // 尝试下一个命名
                }
            }
        } catch (Exception ex) {
            log.debug("审计业务维度：读取属性失败（忽略） | property={} | 原因={}", property, ex.getMessage());
        }
        return null;
    }

    /**
     * 逐层拆开响应包装（如 {@code Result.data}）。
     *
     * @param value 原始返回值
     * @return 最内层负载
     */
    private Object unwrap(Object value) {
        Object current = value;
        for (int depth = 0; depth < MAX_UNWRAP_DEPTH && current != null; depth++) {
            if (AuditPayloadSupport.shouldSkipBodySnapshot(current)) {
                // 流式/资源型对象不能反射取属性（会消费输入流）
                return null;
            }
            Object data = readProperty(current, "data");
            if (data == null || data == current) {
                break;
            }
            current = data;
        }
        return current;
    }

    /**
     * 读取路径变量中的长整型（Spring 会把 URI 模板变量放进请求属性）。
     *
     * @param request  请求
     * @param variable 变量名
     * @return 变量值；不存在或非数字时返回 null
     */
    private Long pathVariableId(HttpServletRequest request, String variable) {
        try {
            Object attribute = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            if (attribute instanceof Map<?, ?> variables) {
                return toLong(variables.get(variable));
            }
        } catch (Exception ex) {
            log.debug("审计业务维度：读取路径变量失败（忽略） | variable={} | 原因={}", variable, ex.getMessage());
        }
        return null;
    }

    /**
     * 当前 HTTP 请求（非 Web 线程返回 null）。
     *
     * @return 请求或 null
     */
    private HttpServletRequest currentRequest() {
        try {
            ServletRequestAttributes attributes =
                    (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            return attributes == null ? null : attributes.getRequest();
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * URI 是否属于"文档"资源。
     *
     * @param uri 请求路径
     * @return true 表示路径中的 {@code id} 是文档ID
     */
    private boolean isDocumentUri(String uri) {
        return uri != null && (uri.startsWith("/api/documents") || uri.startsWith("/api/doc/"));
    }

    /**
     * URI 是否属于"知识库"资源。
     *
     * @param uri 请求路径
     * @return true 表示路径中的 {@code id} 是知识库ID
     */
    private boolean isKnowledgeBaseUri(String uri) {
        return uri != null && (uri.startsWith("/api/knowledge-bases") || uri.startsWith("/api/kb/"));
    }

    /**
     * 任意对象转长整型。
     *
     * @param value 原始值
     * @return 长整型；无法转换返回 null
     */
    private Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            String text = String.valueOf(value).strip();
            return text.isEmpty() ? null : Long.valueOf(text);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 取第一个非空值。
     *
     * @param current 已有值
     * @param candidate 候选值
     * @return 非空的那个
     */
    private Long firstNonNull(Long current, Long candidate) {
        return current != null ? current : candidate;
    }

    /**
     * 解析结果。
     *
     * @param kbId  知识库ID（可为 null）
     * @param docId 文档ID（可为 null）
     */
    public record AuditSubject(Long kbId, Long docId) {

        /**
         * 是否两项都为空。
         *
         * @return true 表示没提取到任何业务维度
         */
        public boolean isEmpty() {
            return kbId == null && docId == null;
        }
    }

    /**
     * 类名推断的中间结果。
     *
     * @param kbId  推断出的知识库ID
     * @param docId 推断出的文档ID
     */
    private record Inferred(Long kbId, Long docId) {

        /** 空结果 */
        private static final Inferred EMPTY = new Inferred(null, null);
    }
}
