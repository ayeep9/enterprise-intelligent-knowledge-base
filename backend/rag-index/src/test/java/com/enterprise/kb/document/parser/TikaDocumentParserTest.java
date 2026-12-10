package com.enterprise.kb.document.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tika 解析器测试。
 *
 * <p>PDF 夹具由 PDFBox 在测试内动态生成，而不是把二进制文件提交进仓库：
 * 这样夹具内容是自解释的、不会随仓库膨胀，也不会出现"没人知道这个 pdf 里是什么"的情况。</p>
 *
 * <p>PDF 正文只用 ASCII：标准 14 号字体不含中文字形，中文内容会显示为空白，
 * 反而测不出真实解析效果。中文场景由 TXT 与切片器测试覆盖。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class TikaDocumentParserTest {

    private static final String PDF_TEXT = "Knowledge base chunking test document";

    private TikaDocumentParser parser;

    @BeforeEach
    void setUp() {
        parser = new TikaDocumentParser();
    }

    @Test
    @DisplayName("应能解析纯文本文件并抽取全部内容")
    void shouldParsePlainText() {
        String content = "企业智能知识库系统\n第一行内容。\n第二行内容。";
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);

        ParsedDocument parsed = parser.parse(new ByteArrayInputStream(bytes), "测试文档.txt");

        assertThat(parsed.isTextBlank()).isFalse();
        assertThat(parsed.text()).contains("企业智能知识库系统");
        assertThat(parsed.text()).contains("第一行内容");
        assertThat(parsed.text()).contains("第二行内容");
    }

    @Test
    @DisplayName("应能解析 Markdown 文件")
    void shouldParseMarkdown() {
        String content = "# 标题\n\n- 要点一\n- 要点二\n";
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);

        ParsedDocument parsed = parser.parse(new ByteArrayInputStream(bytes), "说明.md");

        assertThat(parsed.isTextBlank()).isFalse();
        assertThat(parsed.text()).contains("标题").contains("要点一");
    }

    @Test
    @DisplayName("应能解析带文本层的 PDF")
    void shouldParsePdfWithTextLayer() {
        byte[] pdf = createPdfWithText(PDF_TEXT);

        ParsedDocument parsed = parser.parse(new ByteArrayInputStream(pdf), "手册.pdf");

        assertThat(parsed.isTextBlank()).isFalse();
        assertThat(parsed.text()).contains("Knowledge base chunking test document");
        assertThat(parsed.detectedContentType()).isEqualTo("application/pdf");
    }

    @Test
    @DisplayName("纯图片型 PDF（无文本层）应返回空文本，由上层判定为扫描件")
    void shouldReturnBlankTextForScannedPdf() {
        byte[] pdf = createBlankPdf();

        ParsedDocument parsed = parser.parse(new ByteArrayInputStream(pdf), "扫描件.pdf");

        assertThat(parsed.isTextBlank()).isTrue();
    }

    @Test
    @DisplayName("损坏的字节流应抛出解析异常而不是静默返回空文本")
    void shouldThrowForCorruptedPdf() {
        byte[] corrupted = "%PDF-1.4 this is not a real pdf body".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> parser.parse(new ByteArrayInputStream(corrupted), "坏文件.pdf"))
                .isInstanceOf(DocumentParseException.class)
                .hasMessageContaining("解析文档失败");
    }

    /**
     * 生成一张含文本层的 PDF。
     *
     * @param text 正文（仅限 ASCII）
     * @return PDF 字节
     */
    private byte[] createPdfWithText(String text) {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream contentStream = new PDPageContentStream(document, page)) {
                contentStream.beginText();
                contentStream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                contentStream.newLineAtOffset(50, 700);
                contentStream.showText(text);
                contentStream.endText();
            }
            return save(document);
        } catch (Exception ex) {
            throw new IllegalStateException("生成测试 PDF 失败", ex);
        }
    }

    /**
     * 生成一张空白页 PDF（模拟无文本层的扫描件）。
     *
     * @return PDF 字节
     */
    private byte[] createBlankPdf() {
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            return save(document);
        } catch (Exception ex) {
            throw new IllegalStateException("生成空白 PDF 失败", ex);
        }
    }

    /**
     * 序列化 PDF。
     *
     * @param document PDF 文档
     * @return 字节数组
     * @throws Exception 序列化失败
     */
    private byte[] save(PDDocument document) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        document.save(output);
        return output.toByteArray();
    }
}
