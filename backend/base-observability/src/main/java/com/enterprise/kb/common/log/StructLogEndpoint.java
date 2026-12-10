package com.enterprise.kb.common.log;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 【E-10】结构化日志配置只读端点。
 *
 * <p>只输出<b>元信息</b>：开关状态、白名单、规则字段名与正则，<b>不输出任何原始业务样例</b>，
 * 避免端点本身变成脱敏绕过通道。</p>
 *
 * <p>默认<b>不</b>在 {@code management.endpoints.web.exposure.include} 里，
 * 需要时显式加 {@code struct-log} 才会暴露（与 E-07 的端点暴露策略一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
@Endpoint(id = StructLogEndpoint.ID)
@RequiredArgsConstructor
public class StructLogEndpoint {

    /** 端点 ID */
    public static final String ID = "struct-log";

    private final StructLogProperties properties;

    /**
     * 当前生效的结构化日志与脱敏元信息。
     *
     * @return 元信息视图
     */
    @ReadOperation
    public Map<String, Object> metadata() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", "success");
        view.put("config", properties.view());
        Map<String, Object> runtime = new LinkedHashMap<>();
        StructLogContext context = StructLogContext.current();
        runtime.put("contextActive", context != null);
        runtime.put("path", context == null ? null : context.getPath());
        runtime.put("ip", context == null ? null : context.getIp());
        runtime.put("userId", context == null ? null : context.getUserId());
        runtime.put("contextExtraKeys", context == null ? Set.of() : context.getExtra().keySet());
        view.put("runtime", runtime);
        return view;
    }
}
