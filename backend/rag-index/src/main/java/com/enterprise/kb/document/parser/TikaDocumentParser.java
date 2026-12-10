package com.enterprise.kb.document.parser;

import lombok.extern.slf4j.Slf4j;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.InputStream;

/**
 * 基于 Apache Tika 的解析实现。
 *
 * <p>用 {@link AutoDetectParser} 按内容自动探测格式并分派到对应解析器
 * （PDF→PDFBox、Word/Excel/PPT→POI、纯文本直读），因此本类不需要
 * 维护"扩展名 → 解析器"的映射表，新增格式无需改代码。</p>
 *
 * <p><b>关于线程安全</b>：Tika 并未承诺所有内置解析器都线程安全，
 * 因此这里<b>每次调用新建一个 {@link AutoDetectParser}</b>，以确定性的正确性
 * 换取一点点构造开销。知识库入库属于低频操作，这点开销无关紧要；
 * 若将来解析吞吐成为瓶颈，再改为共享实例并配合压测验证。</p>
 *
 * <p><b>为什么显式限制抽取长度</b>：{@link BodyContentHandler} 传 -1 表示不限制，
 * 因为我们要拿到完整正文用于切片；同时用 Tika 的默认防护（解压炸弹、
 * 超大嵌套等）已经由 tika-core 内置的 SecurityManager 兜底。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class TikaDocumentParser implements DocumentParser {

    /** 抽取文本不做长度截断 */
    private static final int UNLIMITED_TEXT_LENGTH = -1;

    @Override
    public ParsedDocument parse(InputStream inputStream, String fileName) {
        BodyContentHandler handler = new BodyContentHandler(UNLIMITED_TEXT_LENGTH);
        Metadata metadata = new Metadata();
        // 必须告知文件名，否则 Tika 对无扩展名/伪装扩展名的文件只能靠魔数猜测
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName);

        try (InputStream in = inputStream) {
            new AutoDetectParser().parse(in, handler, metadata, new ParseContext());
        } catch (IOException | SAXException | TikaException ex) {
            throw new DocumentParseException("解析文档失败：" + fileName, ex);
        }

        String contentType = metadata.get(Metadata.CONTENT_TYPE);
        String title = metadata.get(TikaCoreProperties.TITLE);
        String text = handler.toString();
        log.debug("文档解析完成 | fileName={} | contentType={} | 文本长度={}",
                fileName, contentType, text.length());
        return new ParsedDocument(text, contentType, title);
    }
}
