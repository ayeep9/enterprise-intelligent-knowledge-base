package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 【P4-08】分词器行为。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P4-08 分词器")
class TokenizerTest {

    private Path vocab(Path dir, String... tokens) throws IOException {
        StringBuilder builder = new StringBuilder();
        for (String token : tokens) {
            builder.append(token).append('\n');
        }
        Path file = dir.resolve("vocab.txt");
        Files.writeString(file, builder.toString(), StandardCharsets.UTF_8);
        return file;
    }

    @Test
    @DisplayName("TC-TK01 WordPiece：CLS/SEP 包裹 + 中文按字切分")
    void wordPieceEncodesChineseByCharacter(@TempDir Path dir) throws IOException {
        Path file = vocab(dir, "[PAD]", "[UNK]", "[CLS]", "[SEP]", "你", "好", "世", "界");
        WordPieceTokenizer tokenizer = WordPieceTokenizer.load(file);
        long[] ids = tokenizer.encode("你好世界", 16);
        assertThat(ids).hasSize(6);
        assertThat(ids[0]).isEqualTo(101L);
        assertThat(ids[ids.length - 1]).isEqualTo(102L);
        assertThat(tokenizer.vocabSize()).isEqualTo(8);
    }

    @Test
    @DisplayName("TC-TK02 WordPiece：未登录词落 UNK，超长截断不超过 maxLen")
    void wordPieceUnknownAndTruncate(@TempDir Path dir) throws IOException {
        Path file = vocab(dir, "[PAD]", "[UNK]", "[CLS]", "[SEP]", "hello");
        WordPieceTokenizer tokenizer = WordPieceTokenizer.load(file);
        long[] unknown = tokenizer.encode("zzzz", 8);
        assertThat(unknown).contains(100L);
        long[] longText = tokenizer.encode("hello hello hello hello", 5);
        assertThat(longText.length).isLessThanOrEqualTo(5);
    }

    @Test
    @DisplayName("TC-TK03 句对编码：query 与 passage 之间必须有 SEP")
    void wordPiecePairEncodingHasSeparator(@TempDir Path dir) throws IOException {
        Path file = vocab(dir, "[PAD]", "[UNK]", "[CLS]", "[SEP]", "问", "答");
        WordPieceTokenizer tokenizer = WordPieceTokenizer.load(file);
        long[] ids = tokenizer.encodePair("问", "答", 16);
        assertThat(ids[0]).isEqualTo(101L);
        assertThat(ids[ids.length - 1]).isEqualTo(102L);
        assertThat(ids).contains(102L);
        long separators = 0;
        for (long id : ids) {
            if (id == 102L) {
                separators++;
            }
        }
        assertThat(separators).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("TC-TK04 简易分词器：id 落在词表内且带首尾特殊符号")
    void simpleTokenizerStaysInVocabulary() {
        SimpleTokenizer tokenizer = new SimpleTokenizer(30522);
        long[] ids = tokenizer.encode("hello 世界", 32);
        assertThat(ids[0]).isEqualTo(101L);
        assertThat(ids[ids.length - 1]).isEqualTo(102L);
        for (long id : ids) {
            assertThat(id).isBetween(0L, 30521L);
        }
        assertThat(tokenizer.name()).isEqualTo("simple");
        assertThat(tokenizer.encode("x", 2)).hasSize(2);
    }
}
