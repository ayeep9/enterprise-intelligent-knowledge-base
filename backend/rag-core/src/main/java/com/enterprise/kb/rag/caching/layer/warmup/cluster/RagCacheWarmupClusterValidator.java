package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 【P3-33】集群预热配置校验器。
 *
 * <p>两条铁律：</p>
 * <ol>
 *   <li>总开关关闭时整块跳过——关掉功能不应该被非法子项阻断；</li>
 *   <li>调用方必须把<b>原始</b> properties 传进来校验。快照里的数值已经被 clamp 到合法区间，
 *       拿快照校验会永远通过，等于把非法配置静默"洗白"（P3-32 踩过这个坑）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Component
@RequiredArgsConstructor
public class RagCacheWarmupClusterValidator {

    /** 跨字段校验：信道名不能为空。 */
    public static final String VIOLATION_CHANNEL_BLANK = "channelName 不能为空";

    /** 跨字段校验：信道名过长。 */
    public static final String VIOLATION_CHANNEL_TOO_LONG =
            "channelName 不能超过 " + RagCacheWarmupClusterProperties.MAX_CHANNEL_NAME_LENGTH + " 个字符";

    private final Validator validator;

    /**
     * 校验配置属性。
     *
     * @param properties 配置属性（原始值）
     * @return 校验结果
     */
    public Result validate(RagCacheWarmupClusterProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验配置属性，并附加额外违规项。
     *
     * @param properties 配置属性（原始值）
     * @param extra      额外违规项（可为 null）
     * @return 校验结果
     */
    public Result validate(RagCacheWarmupClusterProperties properties, List<String> extra) {
        List<String> violations = new ArrayList<>();
        if (extra != null) {
            violations.addAll(extra);
        }
        if (properties == null) {
            violations.add("配置对象为空");
            return new Result(false, violations);
        }
        if (!properties.isEnable()) {
            // 关闭状态：只关注"是否存在"，其余子项一律不校验
            return new Result(violations.isEmpty(), violations);
        }
        Set<ConstraintViolation<RagCacheWarmupClusterProperties>> violationsSet = validator.validate(properties);
        for (ConstraintViolation<RagCacheWarmupClusterProperties> violation : violationsSet) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        String channel = properties.getChannelName() == null ? "" : properties.getChannelName().trim();
        if (channel.isEmpty()) {
            violations.add(VIOLATION_CHANNEL_BLANK);
        } else if (channel.length() > RagCacheWarmupClusterProperties.MAX_CHANNEL_NAME_LENGTH) {
            violations.add(VIOLATION_CHANNEL_TOO_LONG + "（实际=" + channel.length() + "）");
        }
        if (properties.getMsgExpireSec() > RagCacheWarmupClusterProperties.MAX_MSG_EXPIRE_SEC) {
            violations.add("msgExpireSec 不能大于 " + RagCacheWarmupClusterProperties.MAX_MSG_EXPIRE_SEC
                    + "（实际=" + properties.getMsgExpireSec() + "）");
        }
        if (properties.getMaxConcurrentDispatch() > RagCacheWarmupClusterProperties.MAX_CONCURRENT_DISPATCH_LIMIT) {
            violations.add("maxConcurrentDispatch 不能大于 "
                    + RagCacheWarmupClusterProperties.MAX_CONCURRENT_DISPATCH_LIMIT
                    + "（实际=" + properties.getMaxConcurrentDispatch() + "）");
        }
        // 【P3-34】报表开关打开时才有意义的跨字段约束：TTL 太短会让报表在下一个查询前就消失
        if (properties.isReportEnable()) {
            if (properties.getReportTtlSec() < RagCacheWarmupClusterProperties.MIN_REPORT_TTL_SEC) {
                violations.add("reportTtlSec 不能小于 " + RagCacheWarmupClusterProperties.MIN_REPORT_TTL_SEC
                        + "（报表开启时实际=" + properties.getReportTtlSec() + "）");
            }
            String reportPrefix = properties.getReportHashPrefix() == null
                    ? "" : properties.getReportHashPrefix().trim();
            if (reportPrefix.isEmpty()) {
                violations.add("reportHashPrefix 不能为空（报表开启时）");
            }
        }
        // 【P3-35】只读上下文开关打开时才有意义的约束：没有权限码等于给了一个空权限的身份
        if (properties.isSecurityEnable()) {
            String permCode = properties.getSecurityReadOnlyPermissionCode() == null
                    ? "" : properties.getSecurityReadOnlyPermissionCode().trim();
            if (permCode.isEmpty()) {
                violations.add("securityReadOnlyPermissionCode 不能为空（安全上下文开启时）");
            } else if (permCode.length()
                    > RagCacheWarmupClusterProperties.MAX_SECURITY_PERMISSION_CODE_LENGTH) {
                violations.add("securityReadOnlyPermissionCode 不能超过 "
                        + RagCacheWarmupClusterProperties.MAX_SECURITY_PERMISSION_CODE_LENGTH
                        + " 个字符（实际=" + permCode.length() + "）");
            }
            if (properties.getSecurityContextTtlSec()
                    < RagCacheWarmupClusterProperties.MIN_SECURITY_CONTEXT_TTL_SEC) {
                violations.add("securityContextTtlSec 不能小于 "
                        + RagCacheWarmupClusterProperties.MIN_SECURITY_CONTEXT_TTL_SEC
                        + "（实际=" + properties.getSecurityContextTtlSec() + "）");
            }
        }
        return new Result(violations.isEmpty(), violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规项
     */
    public record Result(boolean valid, List<String> violations) {

        /** 通过。 */
        public static Result ok() {
            return new Result(true, List.of());
        }

        /** 拒绝。 */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }

        /** 违规项拼成一句话。 */
        public String describe() {
            return String.join("；", violations);
        }
    }
}
