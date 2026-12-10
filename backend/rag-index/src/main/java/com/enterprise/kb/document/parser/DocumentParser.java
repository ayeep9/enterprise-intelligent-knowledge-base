package com.enterprise.kb.document.parser;

import java.io.InputStream;

/**
 * 文档解析器抽象。
 *
 * <p>把"从文件字节流里抽出纯文本"这件事隔离在接口之后：当前实现是 Tika，
 * 若将来需要接入 OCR（扫描件）或外部解析服务，只需新增实现即可。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface DocumentParser {

    /**
     * 解析文档并抽取纯文本。
     *
     * <p>实现方负责关闭传入的流。</p>
     *
     * @param inputStream 文档字节流
     * @param fileName    原始文件名（Tika 依赖它做格式判断，必须传）
     * @return 解析结果
     * @throws DocumentParseException 解析失败
     */
    ParsedDocument parse(InputStream inputStream, String fileName);
}
