package com.enterprise.kb.document.chunk;

/**
 * Token 数量估算器。
 *
 * <p><b>为什么是"估算"而不是精确分词</b>：精确分词需要引入对应模型的 BPE 词表
 * （如 tiktoken / jtokkit），而本项目对接的 DeepSeek / qwen 本身就与 OpenAI 的
 * 词表不同，"精确"只是相对的。切片长度只需保证不超出嵌入模型的输入上限即可，
 * 估算 20% 以内的偏差对检索质量没有实质影响，却省掉近 100MB 的词表依赖。</p>
 *
 * <p><b>估算规则</b>（刻意偏保守，宁可切小不可切大）：</p>
 * <ul>
 *     <li>CJK 字符（汉字、假名、全角标点）按 <b>1 字符 = 1 token</b> 计</li>
 *     <li>其余非空白字符按 <b>4 字符 = 1 token</b> 计</li>
 * </ul>
 * <p>对中文而言该估算会略微高估 token 数，方向是安全的：切片实际长度会比目标更短，
 * 不会出现"估算 512、实际 800"从而被嵌入模型截断的情况。</p>
 *
 * <p>若将来需要精确计数，替换本类即可，切片器与其余代码无需改动。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class TokenEstimator {

    /** 非 CJK 字符每多少字符折算 1 个 token */
    private static final int NON_CJK_CHARS_PER_TOKEN = 4;

    private TokenEstimator() {
        // 工具类禁止实例化
    }

    /**
     * 估算文本的 token 数。
     *
     * @param text 文本，可为 null
     * @return 估算 token 数，空文本返回 0
     */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjkCount = 0;
        int otherCount = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isCjk(ch)) {
                cjkCount++;
            } else if (!Character.isWhitespace(ch)) {
                otherCount++;
            }
        }
        // 向上取整：宁可多算一点，避免切片超出目标
        int otherTokens = (otherCount + NON_CJK_CHARS_PER_TOKEN - 1) / NON_CJK_CHARS_PER_TOKEN;
        return cjkCount + otherTokens;
    }

    /**
     * 判断是否为 CJK 相关字符。
     *
     * <p>注意：仅按 char 判断，未处理增补平面的罕用汉字（代理对），
     * 这类字符会被当作普通字符折算。对知识库语料而言影响可忽略。</p>
     *
     * @param ch 字符
     * @return true 表示按 1 token/字符 计算
     */
    private static boolean isCjk(char ch) {
        return (ch >= 0x4E00 && ch <= 0x9FFF)      // 中日韩统一表意文字
                || (ch >= 0x3400 && ch <= 0x4DBF)  // 扩展 A
                || (ch >= 0x3000 && ch <= 0x303F)  // CJK 标点
                || (ch >= 0xFF00 && ch <= 0xFFEF)  // 全角字符
                || (ch >= 0x3040 && ch <= 0x30FF); // 日文假名
    }
}
