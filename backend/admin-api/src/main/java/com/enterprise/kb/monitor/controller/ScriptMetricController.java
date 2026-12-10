package com.enterprise.kb.monitor.controller;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【P5-03】宿主机脚本的轻量指标接收端点。
 *
 * <p><b>为什么需要它</b>：{@code scripts/cache-legacy-purge.sh} 跑在宿主机上，它做的事
 * （dry-run 几次、execute 删了哪些前缀、失败没有）只有终端输出，进不了 Grafana。
 * Pushgateway 是标准解法，但为了一个脚本再引入一个常驻组件不划算——项目里已经有
 * Micrometer，开一个只写指标、不读数据的小端点即可。</p>
 *
 * <p><b>为什么只接受极少数指标白名单</b>：这个端点写的是进程内指标注册表，
 * 如果允许脚本随便传指标名和标签，等于把指标系统的命名空间敞开给任意外部调用者
 * （高基数、标签爆炸、甚至覆盖业务指标）。这里只认
 * {@code app.rag.cache.legacy_purge_script} 一个名字 + 固定两组标签值。</p>
 *
 * <p><b>权限</b>：{@code monitor:script-metric}（仅 ROLE_ADMIN，见
 * {@code db/38-script-metric-ops.sql}）；不复用 {@code monitor:view}，避免只读监控账号能写指标。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "19-运维脚本指标", description = "供宿主机脚本回传动作指标（写指标，仅管理员）")
@Slf4j
@RestController
@RequestMapping("/api/monitor")
public class ScriptMetricController {

    /** 允许上报的指标名（白名单，只有清理脚本一个来源） */
    private static final String ALLOWED_METRIC = "app.rag.cache.legacy_purge_script";

    /** 允许的 mode 取值 */
    private static final List<String> ALLOWED_MODES = List.of("dryrun", "execute");

    /** 允许的 outcome 取值 */
    private static final List<String> ALLOWED_OUTCOMES = List.of("success", "fail");

    /** 【P5-04】操作人标签长度上限（超长一律截断，防止脏数据把序列基数撑爆） */
    private static final int OPERATOR_MAX_LENGTH = 64;

    /** 操作人缺失时的占位值 */
    private static final String OPERATOR_UNKNOWN = "unknown";

    /** 操作人合法字符（账号口径：字母数字与 . _ - @，其余一律过滤） */
    private static final String OPERATOR_ALLOWED = "[^A-Za-z0-9._@-]";

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /**
     * 接收脚本上报（失败只返回错误码，不影响脚本侧清理结果）。
     *
     * @param body 请求体：{"metric":"app.rag.cache.legacy_purge_script","mode":"dryrun","outcome":"success"}
     * @return 接收结果
     */
    @Operation(summary = "脚本指标上报", description = "只接受 app.rag.cache.legacy_purge_script（mode=dryrun|execute，outcome=success|fail）")
    @PostMapping("/script-metric")
    @PreAuthorize("hasAuthority('monitor:script-metric')")
    public Result<Map<String, Object>> report(@RequestBody Map<String, Object> body) {
        String metric = str(body, "metric");
        if (metric == null || metric.isBlank()) {
            metric = ALLOWED_METRIC;
        }
        if (!ALLOWED_METRIC.equals(metric.trim())) {
            return Result.fail(400, "不支持的指标名：" + metric + "（仅接受 " + ALLOWED_METRIC + "）");
        }
        String mode = normalize(str(body, "mode"), ALLOWED_MODES, "dryrun");
        String outcome = normalize(str(body, "outcome"), ALLOWED_OUTCOMES, "success");
        String operator = sanitizeOperator(str(body, "operator"));
        if (metrics == null) {
            return Result.fail(500, "指标注册表未装配");
        }
        try {
            metrics.recordCacheLegacyPurgeScript(mode, outcome, operator);
        } catch (RuntimeException ex) {
            log.warn("【P5-03 SCRIPT-METRIC】脚本指标写入失败 | mode={} | outcome={} | operator={} | 原因={}",
                    mode, outcome, operator, ex.toString());
            return Result.fail(500, "指标写入失败：" + ex.getMessage());
        }
        log.info("【P5-03 SCRIPT-METRIC】脚本指标已接收 | metric={} | mode={} | outcome={} | operator={} | 来源={}",
                ALLOWED_METRIC, mode, outcome, operator, str(body, "host"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("accepted", true);
        data.put("metric", ALLOWED_METRIC);
        data.put("mode", mode);
        data.put("outcome", outcome);
        data.put("operator", operator);
        return Result.ok(data);
    }

    /** 取字符串字段（非字符串一律 null）。 */
    private String str(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        return value instanceof String text ? text : null;
    }

    /**
     * 【P5-04】清洗操作人：只留账号字符、截断 64 字符、空值填 unknown。
     *
     * <p>为什么要过滤而不是原样接收：operator 是要进 Prometheus 标签的，
     * 一个带了引号/换行/超长的值会让整条序列变得没法用，甚至把基数撑爆。</p>
     *
     * @param raw 原始值
     * @return 可安全入标签的操作人
     */
    String sanitizeOperator(String raw) {
        if (raw == null || raw.isBlank()) {
            return OPERATOR_UNKNOWN;
        }
        String cleaned = raw.trim().replaceAll(OPERATOR_ALLOWED, "");
        if (cleaned.isBlank()) {
            return OPERATOR_UNKNOWN;
        }
        return cleaned.length() <= OPERATOR_MAX_LENGTH ? cleaned : cleaned.substring(0, OPERATOR_MAX_LENGTH);
    }

    /**
     * 归一标签值：非法值落到默认，而不是报错——
     * 脚本上报是旁路，宁可记成默认口径也不让清理脚本因为一个拼写错误而失败。
     */
    private String normalize(String raw, List<String> allowed, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String value = raw.trim().toLowerCase();
        return allowed.contains(value) ? value : fallback;
    }
}
