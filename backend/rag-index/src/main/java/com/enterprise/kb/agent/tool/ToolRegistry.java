package com.enterprise.kb.agent.tool;

import com.enterprise.kb.agent.core.AgentTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 工具注册表。
 *
 * <p>所有 {@link AgentTool} 由 Spring 自动收集，注册表只负责"按名字找工具"与"列出全部工具"。
 * 新增工具的代价因此被压到最低：<b>写一个 {@code @Component} 实现类即可，注册表零改动</b>。</p>
 *
 * <p>重名工具会直接启动失败，而不是后注册的覆盖前一个——
 * 工具名在 LLM 模式下是模型选择工具的唯一依据，静默覆盖会导致"模型调了 A 却执行了 B"，
 * 这种问题在生产上极难排查。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class ToolRegistry {

    private final Map<String, AgentTool> tools;

    /**
     * 构造注册表。
     *
     * @param toolList Spring 注入的全部工具实现
     * @throws IllegalStateException 存在重名工具时抛出
     */
    public ToolRegistry(List<AgentTool> toolList) {
        Map<String, AgentTool> map = new TreeMap<>();
        for (AgentTool tool : toolList) {
            AgentTool exists = map.put(tool.name(), tool);
            if (exists != null) {
                throw new IllegalStateException("Agent 工具名重复：" + tool.name()
                        + "，冲突实现：" + exists.getClass().getName() + " 与 " + tool.getClass().getName());
            }
        }
        // 用 unmodifiableMap 而不是 Map.copyOf：后者返回的是哈希实现，
        // 迭代顺序只保证"与插入顺序无关"，实测同一份代码在不同 JVM 运行下顺序会变。
        // 工具顺序会进入 LLM 的 tools 数组与日志，不确定的顺序会让请求体无法比对排查
        this.tools = Collections.unmodifiableMap(map);
        log.info("Agent 工具注册完成 | 数量={} | 工具={}", this.tools.size(), this.tools.keySet());
    }

    /**
     * 按名字查找工具。
     *
     * @param name 工具名
     * @return 工具；不存在返回空
     */
    public Optional<AgentTool> find(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(tools.get(name));
    }

    /**
     * 列出全部工具。
     *
     * @return 工具集合（按名称排序，顺序稳定便于测试与文档）
     */
    public Collection<AgentTool> all() {
        return tools.values();
    }

    /**
     * 列出全部工具名。
     *
     * @return 工具名列表
     */
    public List<String> names() {
        return List.copyOf(tools.keySet());
    }

    /**
     * 导出工具定义（LLM 模式下转换为 JSON Schema 用）。
     *
     * @return 工具名 → 定义
     */
    public Map<String, AgentTool> asMap() {
        return new LinkedHashMap<>(tools);
    }
}
