package com.enterprise.kb.document.chunk;

import com.enterprise.kb.document.config.ChunkProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 重叠窗口切片器单元测试。
 *
 * <p>断言的是<b>不变量</b>而非具体切片数量：只要不变量成立，
 * 切片策略的微调（改目标长度、改分隔符优先级）不会让测试变成"改实现就得改测试"
 * 的负担；而不变量一旦被破坏（偏移错位、切片超长、丢内容）必然报错。</p>
 *
 * <p>核心不变量：</p>
 * <ol>
 *     <li>{@code text.substring(charStart, charEnd) == content}（偏移可溯源）</li>
 *     <li>每个切片 token 数不超过目标值</li>
 *     <li>序号从 0 连续递增</li>
 *     <li>charStart 严格递增，且不重叠时区间首尾相接</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RecursiveOverlapChunkerTest {

    /**
     * 构造指定参数的切片器。
     *
     * @param target  目标 token 数
     * @param overlap 重叠 token 数
     * @return 切片器
     */
    private RecursiveOverlapChunker chunker(int target, int overlap) {
        ChunkProperties properties = new ChunkProperties();
        properties.setTargetTokens(target);
        properties.setOverlapTokens(overlap);
        properties.setMinContentChars(2);
        return new RecursiveOverlapChunker(properties);
    }

    /**
     * 断言切片满足全部核心不变量。
     *
     * @param text   原文
     * @param chunks 切片
     * @param target 目标 token 数
     */
    private void assertInvariants(String text, List<TextChunk> chunks, int target) {
        int lastStart = -1;
        int lastEnd = -1;
        for (int i = 0; i < chunks.size(); i++) {
            TextChunk chunk = chunks.get(i);
            assertThat(chunk.index()).as("序号应连续").isEqualTo(i);
            assertThat(chunk.charStart()).as("偏移应合法").isGreaterThanOrEqualTo(0);
            assertThat(chunk.charEnd()).isGreaterThan(chunk.charStart());
            assertThat(chunk.charEnd()).isLessThanOrEqualTo(text.length());
            // 不变式 1：正文必须与偏移严格对应（问答溯源的基础）
            assertThat(chunk.content())
                    .as("切片 %d 的正文应与 [charStart,charEnd) 原文完全一致", i)
                    .isEqualTo(text.substring(chunk.charStart(), chunk.charEnd()));
            // 不变式 2：不得超过目标长度
            assertThat(chunk.tokenCount())
                    .as("切片 %d 的 token 数不应超过目标 %d", i, target)
                    .isLessThanOrEqualTo(target);
            assertThat(chunk.contentLength()).isEqualTo(chunk.content().length());
            // 不变式 4：起点严格递增
            assertThat(chunk.charStart()).as("charStart 应严格递增").isGreaterThan(lastStart);
            // 不变式 5：每片必须比上一片覆盖更靠后的原文，即不得出现"纯重叠的重复切片"
            assertThat(chunk.charEnd())
                    .as("切片 %d 必须包含上一片之外的新内容", i)
                    .isGreaterThan(lastEnd);
            lastStart = chunk.charStart();
            lastEnd = chunk.charEnd();
        }
    }

    @Test
    @DisplayName("空文本、null、纯空白应返回空切片列表")
    void shouldReturnEmptyForBlankText() {
        RecursiveOverlapChunker chunker = chunker(100, 20);

        assertThat(chunker.chunk(null)).isEmpty();
        assertThat(chunker.chunk("")).isEmpty();
        assertThat(chunker.chunk("   \n\n  \t ")).isEmpty();
    }

    @Test
    @DisplayName("短文本应整体成为一个切片，偏移覆盖全文")
    void shouldReturnSingleChunkForShortText() {
        String text = "企业智能知识库系统支持文档上传与检索。";

        List<TextChunk> chunks = chunker(100, 20).chunk(text);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).content()).isEqualTo(text);
        assertThat(chunks.get(0).charStart()).isZero();
        assertThat(chunks.get(0).charEnd()).isEqualTo(text.length());
        assertInvariants(text, chunks, 100);
    }

    @Test
    @DisplayName("超短碎片应被过滤（min-content-chars）")
    void shouldFilterTooShortChunk() {
        // 单字符文本低于 minContentChars=2，不应产出切片
        assertThat(chunker(100, 20).chunk("字")).isEmpty();
    }

    @Test
    @DisplayName("长文本应切成多片，且每片都不超目标长度、偏移可溯源")
    void shouldChunkLongTextWithInvariants() {
        String sentence = "这是用于验证切片器边界行为的一句中文测试文本。";
        String text = sentence.repeat(40);
        int target = 60;

        List<TextChunk> chunks = chunker(target, 15).chunk(text);

        assertThat(chunks).as("长文本应产生多个切片").hasSizeGreaterThan(5);
        assertInvariants(text, chunks, target);
    }

    @Test
    @DisplayName("重叠为 0 时，相邻切片首尾相接且完整覆盖原文")
    void shouldPartitionTextWithoutOverlap() {
        String text = "第一句话内容。第二句话内容。第三句话内容。第四句话内容。第五句话内容。";

        List<TextChunk> chunks = chunker(20, 0).chunk(text);

        assertThat(chunks).hasSizeGreaterThan(1);
        assertInvariants(text, chunks, 20);
        // 首尾相接
        assertThat(chunks.get(0).charStart()).isZero();
        assertThat(chunks.get(chunks.size() - 1).charEnd()).isEqualTo(text.length());
        for (int i = 0; i < chunks.size() - 1; i++) {
            assertThat(chunks.get(i).charEnd())
                    .as("重叠为 0 时第 %d 片末尾应紧接下一片开头", i)
                    .isEqualTo(chunks.get(i + 1).charStart());
        }
    }

    @Test
    @DisplayName("重叠大于 0 时，相邻切片区间应互相覆盖")
    void shouldOverlapAdjacentChunks() {
        // 单句约 23 token；目标 60 可容两整句，重叠 15 虽小于单句长度，
        // 但实现会强制回退一个完整单元，因此仍必须重叠
        String sentence = "这一句用来制造足够长的中文内容以触发多个切片。";
        String text = sentence.repeat(20);

        List<TextChunk> chunks = chunker(60, 15).chunk(text);

        assertThat(chunks).hasSizeGreaterThan(2);
        assertInvariants(text, chunks, 60);
        for (int i = 0; i < chunks.size() - 1; i++) {
            assertThat(chunks.get(i + 1).charStart())
                    .as("第 %d 片应与下一片重叠", i)
                    .isLessThan(chunks.get(i).charEnd());
        }
    }

    @Test
    @DisplayName("切片只含单个单元时无法重叠，但必须正常终止且每片不超长")
    void shouldTerminateWhenOverlapImpossible() {
        // 单句约 23 token，目标 40 只能装下一句：回退任何单元都会原地踏步，
        // 因此只能放弃重叠。关键是必须终止且不产生超长切片。
        String sentence = "这一句用来制造足够长的中文内容以触发多个切片。";
        String text = sentence.repeat(10);

        List<TextChunk> chunks = chunker(40, 15).chunk(text);

        assertThat(chunks).hasSize(10);
        assertInvariants(text, chunks, 40);
        // 无重叠：相邻切片首尾相接
        for (int i = 0; i < chunks.size() - 1; i++) {
            assertThat(chunks.get(i + 1).charStart()).isEqualTo(chunks.get(i).charEnd());
        }
    }

    @Test
    @DisplayName("无标点的超长段落应被硬切且不超长（扫描件/无句读文本场景）")
    void shouldHardSplitTextWithoutPunctuation() {
        // 一整段没有任何句末标点
        String text = "知识库".repeat(300);
        int target = 50;

        List<TextChunk> chunks = chunker(target, 10).chunk(text);

        assertThat(chunks).hasSizeGreaterThan(5);
        assertInvariants(text, chunks, target);
    }

    @Test
    @DisplayName("多段落文本应在段落边界处分片，而不是把段落拦腰截断")
    void shouldRespectParagraphBoundaries() {
        String paragraph = "这是一段结构完整的中文段落，用于验证切片不会把它从中间截断。\n";
        String text = paragraph.repeat(30);

        List<TextChunk> chunks = chunker(60, 0).chunk(text);

        assertThat(chunks).hasSizeGreaterThan(3);
        assertInvariants(text, chunks, 60);
        // 除最后一片外，每片都应以换行结尾（说明切在段落边界）
        for (int i = 0; i < chunks.size() - 1; i++) {
            assertThat(chunks.get(i).content().stripTrailing())
                    .as("第 %d 片应在段落边界结束", i)
                    .endsWith("。");
        }
    }

    @Test
    @DisplayName("回归：重叠不得产出与上一片完全重复的切片（真实端到端联调中发现的缺陷）")
    void shouldNotProduceChunkThatOnlyRepeatsOverlap() {
        // 复现现场：前面几段短内容凑成一片后仍装不下后面的大段，
        // 重叠回退把短内容又带进下一片，而大段依然装不进 => 下一片变成"纯重叠的重复片"。
        // 参数：单行 40 token，目标 100，重叠 30
        String text = "甲".repeat(39) + "。\n"
                + "乙".repeat(39) + "。\n"
                + "丙".repeat(100);

        List<TextChunk> chunks = chunker(100, 30).chunk(text);

        assertInvariants(text, chunks, 100);
        // 去掉重复片后应刚好两片：前两行一片 + 大段一片
        assertThat(chunks).hasSize(2);
        assertThat(chunks.stream().map(TextChunk::content).toList()).doesNotHaveDuplicates();
        assertThat(chunks.get(1).content()).isEqualTo("丙".repeat(100));
    }

    @Test
    @DisplayName("中英混排文本也应满足全部不变量")
    void shouldHandleMixedLanguageText() {
        String text = ("The quick brown fox jumps over the lazy dog. 这是中文测试内容，用于验证混排处理。").repeat(25);
        int target = 80;

        List<TextChunk> chunks = chunker(target, 20).chunk(text);

        assertThat(chunks).hasSizeGreaterThan(3);
        assertInvariants(text, chunks, target);
    }

    @Test
    @DisplayName("重叠值不小于目标值时应拒绝构造，避免出现死循环式切片")
    void shouldRejectInvalidConfiguration() {
        assertThatThrownBy(() -> chunker(100, 100))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("overlap-tokens");
        assertThatThrownBy(() -> chunker(100, 200))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("overlap-tokens");
    }

    @Test
    @DisplayName("切片应覆盖原文的全部有效内容（不丢字）")
    void shouldNotLoseContent() {
        String text = "第一部分内容。\n\n第二部分内容，稍长一些以便形成独立切片。\n\n第三部分内容。";

        List<TextChunk> chunks = chunker(25, 0).chunk(text);

        String joined = String.join("", chunks.stream().map(TextChunk::content).toList())
                .replace("\n", "")
                .replace(" ", "");
        String expected = text.replace("\n", "").replace(" ", "");
        assertThat(joined).isEqualTo(expected);
    }
}
