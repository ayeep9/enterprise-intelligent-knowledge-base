package com.enterprise.kb.common.env;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-08】依赖强弱配置校验器。
 *
 * <p>在应用就绪后（{@link ApplicationReadyEvent}）做一次权威校验并打印生效矩阵：
 * 非法布尔值、未知组件名都会在这里落 WARN。之所以<b>不在校验时改写配置</b>，
 * 是因为回落逻辑已经内建在 {@link EnvironmentHealthCheckProperties.Component#isStrong()}
 * 里——校验器只负责"让人看得见配置被忽略了什么"，不承担行为。</p>
 *
 * <p>为什么不在启动预检阶段做同样的事：预检发生在 {@code ApplicationPreparedEvent}，
 * 那时 Bean 还没创建，只能靠静态工具 {@link DependencyStrengthRules}；
 * 两处都调用同一份规则，避免出现两套判定。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DependencyStrengthConfigValidator implements ApplicationListener<ApplicationReadyEvent> {

    /** 固定日志前缀 */
    public static final String LOG_TAG = "【E-08 DEP-STRENGTH】";

    private final Environment environment;

    private final EnvironmentHealthCheckProperties properties;

    /** 最近一次校验发现的违规项 */
    private volatile List<String> lastViolations = List.of();

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        validate();
    }

    /**
     * 执行一次校验并打印生效矩阵。
     *
     * @return 违规项（空表示配置合法）
     */
    public List<String> validate() {
        List<String> violations = DependencyStrengthRules.violations(environment);
        lastViolations = List.copyOf(violations);
        for (String violation : violations) {
            log.warn("{}强弱配置被忽略，已回落默认矩阵 | {} | profile={}", LOG_TAG, violation, profile());
        }
        log.info("{}依赖强弱矩阵生效 | profile={} | matrix={} | 违规项={}",
                LOG_TAG, profile(), matrix(), violations.size());
        return violations;
    }

    /**
     * 当前生效的强弱矩阵。
     *
     * @return 组件名 → 是否强依赖
     */
    public Map<String, Boolean> matrix() {
        return DependencyStrengthRules.matrix(properties.getComponents());
    }

    /**
     * 最近一次校验的违规项。
     *
     * @return 违规项列表
     */
    public List<String> lastViolations() {
        return lastViolations;
    }

    /**
     * 组件强弱汇总（供端点/健康明细展示，如 {@code strong=[nacos, mysql]}）。
     *
     * @return 汇总视图
     */
    public Map<String, Object> summary() {
        Map<String, Object> view = new LinkedHashMap<>();
        Map<String, Boolean> matrix = matrix();
        view.put("matrix", matrix);
        view.put("strong", matrix.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList());
        view.put("weak", matrix.entrySet().stream().filter(e -> !e.getValue()).map(Map.Entry::getKey).toList());
        view.put("violations", lastViolations);
        return view;
    }

    private String profile() {
        String[] active = environment.getActiveProfiles();
        if (active.length > 0 && active[0] != null && !active[0].isBlank()) {
            return active[0];
        }
        String[] defaults = environment.getDefaultProfiles();
        return defaults.length > 0 ? defaults[0] : "default";
    }
}
