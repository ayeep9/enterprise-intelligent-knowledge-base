package com.enterprise.kb.rag.rerank.strategy;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 【P3-17】重排策略工厂：把"配置里的策略"映射成"具体的重排实现"。
 *
 * <p><b>为什么不用 if/else 链</b>：策略会继续增加（比如以后的 cross-encoder 本地重排、LLM 重排），
 * 每加一种都要回来改一处 if，而且很容易漏改其中一处（日志里一套、执行里另一套）。
 * 这里让每个实现自带 {@link RerankService#strategy()}，工厂只管建索引，
 * 新增策略 = 新增一个带 {@code @Component} 的实现类，<b>零改动</b>。</p>
 *
 * <p><b>Bean 存在性不再由开关决定（P3-18 起）</b>：三个实现<b>始终</b>注册到容器，
 * {@link #resolve()} 按"当前生效策略"挑实现。P3-17 时它们标了
 * {@code @ConditionalOnProperty(enabled=true)}，导致 Nacos 把 {@code enabled} 从 false 推成 true
 * 时容器里根本没有实现——热刷新"开了也没用"。改成常驻注册后，热开启/热切换才真正成立，
 * 代价只是三个轻量对象（模型实现的线程池已改为懒加载）。</p>
 *
 * <p><b>策略可运行期切换</b>：{@link #resolve()} 每次按
 * {@link RerankConfigService#current()} 的 {@code effectiveStrategy()} 现取实现，
 * 配置热刷新后新请求立即按新策略执行，无需重启。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RerankStrategyFactory {

    private final RerankProperties properties;

    /**
     * 【P3-18】已校验的配置快照（热刷新后的真值来源）。
     *
     * <p>字段注入而非构造器：P3-17 单测直接 {@code new RerankStrategyFactory(properties, list)}，
     * 不注入时回退直读 properties，存量用例零改动。</p>
     */
    @Autowired(required = false)
    private RerankConfigService configService;

    /** 策略 → 实现（同名策略重复注册时保留第一个并告警） */
    private final Map<RerankStrategy, RerankService> services = new EnumMap<>(RerankStrategy.class);

    /**
     * 构造工厂。
     *
     * @param properties 策略配置
     * @param implementations 容器内全部重排实现（可能为空）
     */
    public RerankStrategyFactory(RerankProperties properties, List<RerankService> implementations) {
        this.properties = properties;
        if (implementations != null) {
            for (RerankService service : implementations) {
                RerankService exists = services.putIfAbsent(service.strategy(), service);
                if (exists != null) {
                    log.warn("【P3-17】重排策略重复注册，保留先注册的实现 | 策略={} | 已存在={} | 忽略={}",
                            service.strategy(), exists.getClass().getSimpleName(),
                            service.getClass().getSimpleName());
                }
            }
        }
        log.info("【P3-17】重排策略工厂初始化完成 | 已注册={} | 当前生效={}",
                services.keySet(), current().effectiveStrategy());
    }

    /**
     * 按当前配置解析实现。
     *
     * @return 实现（未开启或策略无实现时为空）
     */
    public Optional<RerankService> resolve() {
        return resolve(current().effectiveStrategy());
    }

    /**
     * 按指定策略解析实现。
     *
     * @param strategy 策略（null 视为 NONE）
     * @return 实现（无实现时为空）
     */
    public Optional<RerankService> resolve(RerankStrategy strategy) {
        if (strategy == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(services.get(strategy));
    }

    /**
     * 当前是否有生效的重排策略。
     *
     * @return true=需要重排
     */
    public boolean active() {
        return current().active() && resolve().isPresent();
    }

    /**
     * 当前生效策略。
     *
     * @return 策略（不为 null）
     */
    public RerankStrategy effectiveStrategy() {
        return current().effectiveStrategy();
    }

    /**
     * 当前生效配置：优先读已校验快照，未注入时回退直读配置 Bean。
     *
     * @return 配置（永不为 null）
     */
    private RerankConfig current() {
        return configService != null ? configService.current() : RerankConfig.from(properties);
    }
}
