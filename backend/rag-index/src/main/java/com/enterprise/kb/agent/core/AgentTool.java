package com.enterprise.kb.agent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Agent 工具抽象。
 *
 * <p><b>工具为什么返回失败而不是抛异常</b>：在 ReAct 循环里，"工具报错"本身就是
 * 一条需要被 agent 看到的<b>观测结果</b>——模型看到"该知识库无权访问"后可以改用别的参数重试，
 * 直接抛异常则整个循环被中断，Agent 失去了纠错机会。
 * 因此参数错误、权限不足、资源不存在统一走 {@code success=false}，
 * 只有真正未预期的异常才由引擎兜底捕获并同样转为失败观测。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface AgentTool {

    /**
     * 工具名称（LLM 模式下作为 function name，必须稳定且唯一）。
     *
     * @return 名称
     */
    String name();

    /**
     * 工具说明（LLM 模式下作为 function description，决定模型是否选它）。
     *
     * @return 说明
     */
    String description();

    /**
     * 参数定义（LLM 模式下生成 JSON Schema）。
     *
     * @return 参数列表
     */
    List<ToolParameter> parameters();

    /**
     * 执行工具。
     *
     * @param arguments 参数（来自规划器或模型的 function call）
     * @param context   执行上下文（含当前用户可见的知识库范围）
     * @return 执行结果；预期内的失败用 {@code success=false} 表达
     */
    ToolResult execute(Map<String, Object> arguments, AgentContext context);

    /**
     * 工具参数定义。
     *
     * @param name        参数名
     * @param type        类型（string / integer / array）
     * @param description 说明
     * @param required    是否必填
     */
    record ToolParameter(String name, String type, String description, boolean required) {
    }

    /**
     * 执行上下文。
     *
     * <p>{@code visibleKbIds} 由引擎在进入循环前一次性算出（复用阶段 2 的知识库成员权限），
     * 工具据此做过滤——<b>工具入参无权绕过权限</b>，只能收窄。</p>
     *
     * @param query        用户原始查询
     * @param visibleKbIds 当前用户可见的知识库ID
     * @param topK         期望返回条数
     */
    record AgentContext(String query, List<Long> visibleKbIds, int topK) {
    }

    /**
     * 工具执行结果。
     *
     * @param success 是否成功
     * @param summary 人类可读的观测摘要（会进入对话历史）
     * @param data    结构化数据（供答案组装与前端使用）
     */
    record ToolResult(boolean success, String summary, Map<String, Object> data) {

        /**
         * 构造成功结果。
         *
         * @param summary 摘要
         * @param data    结构化数据
         * @return 结果
         */
        public static ToolResult ok(String summary, Map<String, Object> data) {
            return new ToolResult(true, summary, data);
        }

        /**
         * 构造失败结果。
         *
         * @param summary 失败原因
         * @return 结果
         */
        public static ToolResult fail(String summary) {
            return new ToolResult(false, summary, Map.of());
        }
    }

    /**
     * 读取字符串参数。
     *
     * @param arguments 参数表
     * @param key       键
     * @return 字符串；缺失返回 null
     */
    static String stringArg(Map<String, Object> arguments, String key) {
        Object value = arguments == null ? null : arguments.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }

    /**
     * 读取必填字符串参数。
     *
     * @param arguments 参数表
     * @param key       键
     * @return 字符串
     * @throws IllegalArgumentException 缺失或为空
     */
    static String requireStringArg(Map<String, Object> arguments, String key) {
        String value = stringArg(arguments, key);
        if (value == null) {
            throw new IllegalArgumentException("缺少必填参数：" + key);
        }
        return value;
    }

    /**
     * 读取整型参数。
     *
     * @param arguments  参数表
     * @param key        键
     * @param defaultVal 默认值
     * @return 整型值
     */
    static int intArg(Map<String, Object> arguments, String key, int defaultVal) {
        Object value = arguments == null ? null : arguments.get(key);
        if (value == null) {
            return defaultVal;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException ex) {
            return defaultVal;
        }
    }

    /**
     * 读取长整型参数。
     *
     * @param arguments 参数表
     * @param key       键
     * @return 长整型；缺失返回 null
     */
    static Long longArg(Map<String, Object> arguments, String key) {
        Object value = arguments == null ? null : arguments.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).strip());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 读取长整型列表参数（兼容单值与数组两种写法）。
     *
     * @param arguments 参数表
     * @param key       键
     * @return 列表；缺失返回空列表
     */
    static List<Long> longListArg(Map<String, Object> arguments, String key) {
        Object value = arguments == null ? null : arguments.get(key);
        if (value == null) {
            return List.of();
        }
        List<Long> result = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                Long parsed = toLong(item);
                if (parsed != null) {
                    result.add(parsed);
                }
            }
        } else {
            Long parsed = toLong(value);
            if (parsed != null) {
                result.add(parsed);
            }
        }
        return result;
    }

    /**
     * 截断长文本。
     *
     * <p>观测结果会进入下一轮的对话上下文，不截断的话几轮之后上下文会被
     * 原文淹没，模型的注意力会被无关内容稀释。截断处补省略号，保留"这里被截了"的信号。</p>
     *
     * @param text     原文
     * @param maxChars 最大字符数
     * @return 截断后的文本
     */
    static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String normalized = text.strip();
        if (normalized.length() <= maxChars) {
            return normalized;
        }
        return normalized.substring(0, Math.max(1, maxChars)) + "…";
    }

    /**
     * 把任意对象转为 Long。
     *
     * @param value 原始值
     * @return 长整型；无法转换返回 null
     */
    private static Long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).strip());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
