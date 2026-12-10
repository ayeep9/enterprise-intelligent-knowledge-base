package com.enterprise.kb.knowledgebase.alert;

import com.enterprise.kb.knowledgebase.config.KbCountInspectProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;

/**
 * 【P2-09】默认告警实现：日志告警 + 可选 webhook 推送。
 *
 * <p><b>日志告警</b>：始终输出 WARN 级日志（含结构化明细），运维可通过日志采集/告警平台接走。</p>
 * <p><b>webhook</b>：仅当 {@code kb.count-inspect.webhook-url} 配置时推送；
 * 推送失败只记日志，绝不影响巡检主流程（告警不应该成为新的故障点）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DefaultCountInspectAlertPublisher implements CountInspectAlertPublisher {

    private final KbCountInspectProperties properties;

    private final RestClient.Builder restClientBuilder;

    @Override
    public void publish(String title, String content, Map<String, Object> details) {
        // 1) 日志告警（默认通道）
        log.warn("[计数巡检告警] {} | {} | 明细={}", title, content, details);

        // 2) webhook（预留扩展点，未配置则跳过）
        String webhookUrl = properties.getWebhookUrl();
        if (webhookUrl == null || webhookUrl.isBlank()) {
            return;
        }
        try {
            restClientBuilder.build()
                    .post()
                    .uri(webhookUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(details)
                    .retrieve()
                    .toBodilessEntity();
            log.info("计数巡检告警已推送到 webhook | title={}", title);
        } catch (Exception ex) {
            log.warn("计数巡检告警 webhook 推送失败（不影响巡检） | 原因={}", ex.getMessage());
        }
    }
}
