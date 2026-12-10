package com.enterprise.kb.document.chunk;

import java.util.List;

/**
 * 文本切片器抽象。
 *
 * <p>输入是归一化后的全文，输出是按序排列、带字符偏移的切片。
 * 实现必须是纯函数（无副作用、无状态），便于单元测试与将来替换策略
 * （如按语义相似度断点切分）。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface TextChunker {

    /**
     * 切分文本。
     *
     * @param text 归一化后的全文
     * @return 切片列表；文本为空时返回空列表
     */
    List<TextChunk> chunk(String text);
}
