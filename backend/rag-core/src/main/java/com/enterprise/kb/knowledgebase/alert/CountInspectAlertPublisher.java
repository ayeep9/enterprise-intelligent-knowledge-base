package com.enterprise.kb.knowledgebase.alert;

import java.util.Map;

/**
 * 【P2-09】计数巡检告警发布器（扩展点）。
 *
 * <p>项目此前没有统一告警组件，这里定义一个最小抽象：
 * 默认实现走"日志告警"，并预留 webhook 通道（配置 {@code kb.count-inspect.webhook-url} 后同时推送）。</p>
 *
 * <p>接入其它通道（企业微信/钉钉/Sentry/Micrometer Alertmanager）时，
 * 只需新增一个实现类，或把本接口的实现替换为适配器即可，巡检逻辑无需改动。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface CountInspectAlertPublisher {

    /**
     * 发布一条巡检告警。
     *
     * @param title   告警标题
     * @param content 人类可读摘要
     * @param details 结构化明细（用于 webhook JSON 载荷）
     */
    void publish(String title, String content, Map<String, Object> details);
}
