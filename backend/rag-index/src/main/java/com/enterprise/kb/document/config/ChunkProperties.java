package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 切片策略配置，对应 {@code kb.chunk.*}。
 *
 * <p>目标 token 数决定单个切片的语义完整度与检索粒度：
 * 太小会割裂语义，太大则召回不精准且浪费上下文窗口。
 * 512 token 是 RAG 场景的常用折中值；100 token 重叠用于避免
 * "关键句正好被切在边界上"导致召回丢失。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.chunk")
public class ChunkProperties {

    /** 单个切片的目标 token 数（上限），默认 512 */
    private int targetTokens = 512;

    /** 相邻切片的重叠 token 数，默认 100，必须小于 targetTokens */
    private int overlapTokens = 100;

    /**
     * 切片内容为空或全为空白时的最小有效字符数。
     * 小于该值的碎片切片会被丢弃，避免产生无检索价值的脏切片。
     */
    private int minContentChars = 2;
}
