package com.enterprise.kb.system.controller;

import com.enterprise.kb.common.api.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查 / 连通性探测接口。
 *
 * <p>阶段1的验收入口：前端首页调用 {@code /api/health/ping}，
 * 能拿到 {@code code = 0} 即证明「前端 → 后端 → 统一响应体」整条链路打通。</p>
 *
 * <p>{@code /api/health/echo} 用于验证参数校验与全局异常处理链路，
 * 不传参数时返回 10001 而非 500。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Validated
@Tag(name = "01-健康检查", description = "服务存活与连通性探测")
@RestController
@RequestMapping("/api/health")
public class HealthController {

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Value("${spring.application.name:enterprise-knowledge-base}")
    private String applicationName;

    @Value("${kb.app.version:1.0.0}")
    private String applicationVersion;

    @Value("${kb.app.stage:阶段1-项目初始化}")
    private String currentStage;

    /**
     * 连通性探测。
     *
     * @return 应用名、版本、当前阶段、服务端时间
     */
    @Operation(summary = "连通性探测", description = "返回应用基本信息，用于前后端连通性验收")
    @GetMapping("/ping")
    public Result<Map<String, Object>> ping() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("application", applicationName);
        data.put("version", applicationVersion);
        data.put("stage", currentStage);
        data.put("status", "UP");
        data.put("serverTime", LocalDateTime.now().format(TIME_FORMATTER));
        log.info("健康检查被调用");
        return Result.ok(data);
    }

    /**
     * 参数回显，用于验证参数校验与全局异常处理链路。
     *
     * @param message 待回显内容，不允许空白，长度不超过 100
     * @return 原样回显
     */
    @Operation(summary = "参数回显", description = "验证参数校验与全局异常处理是否生效")
    @GetMapping("/echo")
    public Result<Map<String, Object>> echo(
            @Parameter(description = "待回显内容，不能为空", required = true)
            @RequestParam("message")
            @NotBlank(message = "message 不能为空")
            @Size(max = 100, message = "message 长度不能超过 100") String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("echo", message);
        data.put("length", message.length());
        return Result.ok("回显成功", data);
    }
}
