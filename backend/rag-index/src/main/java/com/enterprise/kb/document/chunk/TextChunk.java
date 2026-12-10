package com.enterprise.kb.document.chunk;

/**
 * 单个文本切片。
 *
 * <p>{@code charStart / charEnd} 是切片在<b>归一化后全文</b>中的字符偏移，
 * 语义为左闭右开 {@code [charStart, charEnd)}。满足不变式：</p>
 * <pre>
 * normalizedText.substring(charStart, charEnd).equals(content)
 * </pre>
 * <p>这个不变式是问答溯源能力的基础——阶段 6/7 要回答"这句话出自原文哪一段"，
 * 靠的就是这对偏移。测试中有专门用例守护该不变式。</p>
 *
 * <p>由于存在重叠，相邻切片的区间会互相覆盖（{@code chunk[i].charEnd > chunk[i+1].charStart}），
 * 这是刻意设计而非缺陷。</p>
 *
 * @param index      切片序号，从 0 开始且连续
 * @param content    切片正文
 * @param charStart  起始字符偏移（含）
 * @param charEnd    结束字符偏移（不含）
 * @param tokenCount 估算 token 数
 * @author 企业智能知识库项目组
 */
public record TextChunk(int index, String content, int charStart, int charEnd, int tokenCount) {

    /**
     * 正文的字符数。
     *
     * @return 字符数
     */
    public int contentLength() {
        return content == null ? 0 : content.length();
    }
}
