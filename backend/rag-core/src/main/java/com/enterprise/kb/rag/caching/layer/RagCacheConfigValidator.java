package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 【P3-20】分层缓存配置校验器（JSR380 + 跨字段规则）。
 *
 * <p><b>为什么不用 {@code @Validated} 声明式校验</b>：声明式校验失败会在绑定阶段直接抛异常，
 * 而 Nacos 推错一个字段不应该让正在跑的检索链挂掉。这里改为"显式调用 + 返回违规清单"，
 * 由 {@link RagCacheConfigService} 决定拒绝刷新并保留旧快照。</p>
 *
 * <p><b>校验规则</b>：</p>
 * <ol>
 *     <li>字段级：容量/超时/TTL 不许为负（注解上取 {@code >=1}）、权重与阈值落在 [0,1]；</li>
 *     <li>{@code layer} 只允许 {@code single} / {@code multi}；</li>
 *     <li>{@code multi} 模式下 {@code redisTtlMs} 必须大于 0（否则 L2 永不命中，等于白配）；</li>
 *     <li>{@code invalidateStrategy} 只允许 {@code ttl} / {@code manual} / {@code on-kb-update}；</li>
 *     <li>{@code cacheExcludeKbIds} 不允许出现非正数（0 与负数都不可能是合法知识库ID）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheConfigValidator {

    /**
     * 【P3-21】判断字段是否属于"缓存防护"子配置。
     *
     * <p>用于在 {@code enable-cache-protect=false} 时跳过这些字段的字段级校验——
     * 关掉开关就意味着这些子项不生效，此时还拦着非法值只会让运维无法先把功能关掉。</p>
     *
     * @param path 字段路径
     * @return true=属于防护子配置
     */
    private boolean isProtectField(String path) {
        if (path == null) {
            return false;
        }
        return path.startsWith("singleFlight") || path.startsWith("bloom");
    }
    /** 排除知识库列表的最大长度（防止误把整库清单塞进来） */
    public static final int MAX_EXCLUDE_KB_SIZE = 500;

    /** 【P3-21】布隆白名单的最大长度 */
    public static final int MAX_BLOOM_KB_SIZE = 500;

    private final Validator validator;

    /**
     * 校验配置属性。
     *
     * @param candidate 候选配置
     * @return 校验结果
     */
    public Result validate(RagCacheLayerProperties candidate) {
        if (candidate == null) {
            return Result.rejected(List.of("配置对象为空"));
        }
        List<String> violations = new ArrayList<>();
        boolean protectEnabled = candidate.isEnableCacheProtect();
        Set<ConstraintViolation<RagCacheLayerProperties>> fieldViolations = validator.validate(candidate);
        for (ConstraintViolation<RagCacheLayerProperties> violation : fieldViolations) {
            String path = violation.getPropertyPath().toString();
            if (!protectEnabled && isProtectField(path)) {
                // 防护总开关关闭时，防护子项的字段级注解也不再拦人：
                // 允许运维先关开关、再慢慢清理非法子配置（否则永远关不掉）
                continue;
            }
            if (!candidate.isRedisCircuitEnable() && RagCacheCircuitValidator.isCircuitField(path)) {
                // 【P3-22】熔断总开关关闭时同理：先关开关，再清理非法子配置
                continue;
            }
            violations.add(path + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        CacheLayerMode mode = CacheLayerMode.fromCode(candidate.getLayer());
        if (!CacheLayerMode.isKnown(candidate.getLayer())) {
            violations.add("layer 未知取值（实际=" + candidate.getLayer() + "，允许 single|multi）");
        }
        if (mode == CacheLayerMode.MULTI && candidate.getRedisTtlMs() <= 0) {
            violations.add("redisTtlMs 在 multi 模式下必须大于 0（实际=" + candidate.getRedisTtlMs() + "）");
        }
        if (!RagCacheLayerProperties.InvalidateStrategy.isKnown(candidate.getInvalidateStrategy())) {
            violations.add("invalidateStrategy 未知取值（实际=" + candidate.getInvalidateStrategy()
                    + "，允许 ttl|manual|on-kb-update）");
        }
        List<Long> exclude = candidate.getCacheExcludeKbIds();
        if (exclude != null) {
            if (exclude.size() > MAX_EXCLUDE_KB_SIZE) {
                violations.add("cacheExcludeKbIds 数量超限（实际=" + exclude.size()
                        + "，上限=" + MAX_EXCLUDE_KB_SIZE + "）");
            }
            for (Long kbId : exclude) {
                if (kbId == null || kbId <= 0) {
                    violations.add("cacheExcludeKbIds 存在非法知识库ID（实际=" + kbId + "）");
                    break;
                }
            }
        }
        if (candidate.getRedisTtlMs() > 0 && candidate.getLocalTtlMs() > 0
                && candidate.getLocalTtlMs() > candidate.getRedisTtlMs()) {
            // 只提示不拒绝：本地 TTL 比 Redis 长会让"第二级比第一级先过期"，通常不是本意，但不致命
            log.warn("【P3-20】本地缓存 TTL 大于 Redis TTL，L1 会持有比 L2 更久的结果 | localTtlMs={} | redisTtlMs={}",
                    candidate.getLocalTtlMs(), candidate.getRedisTtlMs());
        }
        validateProtect(candidate, violations);
        // 【P3-22】Redis 熔断子配置（总开关关闭时 check 内部整块跳过）
        RagCacheCircuitValidator.check(candidate, validator, violations);
        return violations.isEmpty() ? Result.ok() : Result.rejected(violations);
    }

    /**
     * 【P3-21】缓存防护配置的跨字段校验。
     *
     * <p>这里只校验"配了也一定跑不起来"的取值：等待时长/排队上限为负会让 single-flight 立刻超时或永不排队，
     * cron 非法会让重建任务从启动起就静默不执行，误判率越界会让 Guava 抛异常导致布隆整块不可用。</p>
     *
     * @param candidate  候选配置
     * @param violations 违规清单（追加写）
     */
    private void validateProtect(RagCacheLayerProperties candidate, List<String> violations) {
        if (!candidate.isEnableCacheProtect()) {
            // 防护整体关闭时不校验子项：允许运维先关开关、再慢慢清理非法子配置
            return;
        }
        if (candidate.getSingleFlightMaxWaitMs() <= 0) {
            violations.add("singleFlightMaxWaitMs 必须大于 0（实际=" + candidate.getSingleFlightMaxWaitMs() + "）");
        }
        if (candidate.getSingleFlightMaxConcurrent() <= 0) {
            violations.add("singleFlightMaxConcurrent 必须大于 0（实际=" + candidate.getSingleFlightMaxConcurrent() + "）");
        }
        if (candidate.isBloomEnable()) {
            if (!isValidFpp(candidate.getBloomFpp())) {
                violations.add("bloomFpp 必须落在开区间 (0,1) 内（实际=" + candidate.getBloomFpp() + "）");
            }
            if (candidate.getBloomExpectedInsertions() <= 0) {
                violations.add("bloomExpectedInsertions 必须大于 0（实际="
                        + candidate.getBloomExpectedInsertions() + "）");
            }
            String cron = candidate.getBloomRebuildCron();
            if (cron == null || cron.isBlank() || !CronExpression.isValidExpression(cron.trim())) {
                violations.add("bloomRebuildCron 不是合法的 cron 表达式（实际=" + cron + "）");
            }
            List<Long> whiteList = candidate.getBloomKbWhiteList();
            if (whiteList != null) {
                if (whiteList.size() > MAX_BLOOM_KB_SIZE) {
                    violations.add("bloomKbWhiteList 数量超限（实际=" + whiteList.size()
                            + "，上限=" + MAX_BLOOM_KB_SIZE + "）");
                }
                for (Long kbId : whiteList) {
                    if (kbId == null || kbId <= 0) {
                        violations.add("bloomKbWhiteList 存在非法知识库ID（实际=" + kbId + "）");
                        break;
                    }
                }
            }
        }
    }

    private boolean isValidFpp(double fpp) {
        return !Double.isNaN(fpp) && fpp > 0D && fpp < 1D;
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规清单
     */
    public record Result(boolean valid, List<String> violations) {

        /**
         * 通过。
         *
         * @return 结果
         */
        public static Result ok() {
            return new Result(true, List.of());
        }

        /**
         * 拒绝。
         *
         * @param violations 违规清单
         * @return 结果
         */
        public static Result rejected(List<String> violations) {
            return new Result(false, violations == null ? List.of() : List.copyOf(violations));
        }

        /**
         * 违规明细单行化（日志用）。
         *
         * @return 单行文本
         */
        public String describe() {
            return violations.stream().filter(Objects::nonNull).reduce((a, b) -> a + "; " + b).orElse("");
        }
    }
}
