package com.enterprise.kb.document.chunk;

import com.enterprise.kb.document.config.ChunkProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 递归重叠窗口切片器。
 *
 * <p><b>算法（两阶段，刻意不用"按字符数硬切"）</b>：</p>
 * <ol>
 *     <li><b>切分成原子单元</b>：先按换行切段落；段落超过目标长度时按句末标点
 *         （。！？；. ! ? ;）切句；句子仍然超长（例如整段没有标点）时按字符硬切兜底。
 *         每个单元都记录它在全文中的绝对偏移。</li>
 *     <li><b>贪心装箱 + 尾部重叠</b>：把单元依次装入当前切片，直到再加一个就超过
 *         目标 token 数；然后从切片<b>尾部</b>回退若干个单元构成下一片的开头重叠。</li>
 * </ol>
 *
 * <p><b>为什么这样做</b>：按固定字符数硬切会把句子拦腰截断，检索时召回的是
 * "半句话"，既伤语义又浪费上下文。按自然边界切分再装箱，能保证绝大多数切片
 * 是完整的句子/段落。</p>
 *
 * <p><b>重叠为什么取整单元而不是整字符</b>：重叠的目的是防止关键句正好落在
 * 边界上被割裂；按整单元回退可以保证重叠部分本身也是语义完整的。
 * 代价是实际重叠量是"不超过配置值"的近似值，而非精确值。</p>
 *
 * <p><b>重叠的边界情况</b>：若单个语义单元本身就大于重叠预算（例如一句话很长、
 * 而重叠只配了 100 token），按预算回退会一个单元都取不到。此时实现会<b>强制回退
 * 一个单元</b>，宁可实际重叠量超过配置值，也不让重叠配置静默失效。
 * 唯一的例外是当前切片只含一个单元——那种情况下回退会让起点原地踏步，
 * 只能放弃重叠（否则会死循环）。</p>
 *
 * <p><b>消除"纯重叠切片"</b>：重叠有可能把新内容全部挤掉——例如前面几段短内容刚好
 * 凑成一片、后面跟着一个塞不进当前片的超大单元时，下一片会变成"只由重叠内容组成、
 * 与上一片完全重复"的零价值切片。实现对此做了处理：一旦发现本片完全落在上一片的
 * 范围内，就放弃重叠、直接从上一片末尾继续装箱。宁可少一次重叠，
 * 也不往向量库里灌重复内容。</p>
 *
 * <p><b>不变式</b>：每片必比上一片覆盖更靠后的原文（{@code charEnd} 严格递增），
 * 该性质由单元测试守护。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RecursiveOverlapChunker implements TextChunker {

    /** 句末标点：中英文都要覆盖 */
    private static final String SENTENCE_ENDINGS = "。！？；!?;";

    private final ChunkProperties properties;

    public RecursiveOverlapChunker(ChunkProperties properties) {
        this.properties = properties;
        if (properties.getOverlapTokens() >= properties.getTargetTokens()) {
            throw new IllegalStateException(
                    "切片配置非法：kb.chunk.overlap-tokens(" + properties.getOverlapTokens()
                            + ") 必须小于 kb.chunk.target-tokens(" + properties.getTargetTokens() + ")");
        }
    }

    @Override
    public List<TextChunk> chunk(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        int targetTokens = properties.getTargetTokens();
        int overlapTokens = properties.getOverlapTokens();

        List<Unit> units = splitIntoUnits(text, targetTokens);
        if (units.isEmpty()) {
            return List.of();
        }

        List<TextChunk> rawChunks = new ArrayList<>();
        int start = 0;
        int index = 0;
        // 上一片结束的单元下标（不含）；用于识别并消除"纯重叠切片"
        int previousEnd = 0;
        while (start < units.size()) {
            int end = packFrom(units, start, targetTokens);

            // 消除"纯重叠切片"：若本片完全落在上一片的单元范围内，说明重叠把新内容
            // 全挤掉了（典型场景：剩余内容是一个装不进当前片的超大单元），
            // 此时产出的切片与上一片内容完全重复，属于零价值切片。
            // 处理方式是放弃重叠，直接从上一片末尾继续装箱——
            // 宁可少一次重叠，也不要喂给向量库一堆重复内容。
            if (start < previousEnd && end <= previousEnd) {
                start = previousEnd;
                end = packFrom(units, start, targetTokens);
            }

            rawChunks.add(buildChunk(index++, text, units, start, end));
            previousEnd = end;
            if (end >= units.size()) {
                break;
            }

            // ---- 尾部重叠：回退若干单元作为下一片的开头 ----
            int nextStart = end;
            int overlapSum = 0;
            while (nextStart > start) {
                int unitTokens = units.get(nextStart - 1).tokens();
                if (overlapSum + unitTokens > overlapTokens) {
                    break;
                }
                overlapSum += unitTokens;
                nextStart--;
            }
            // 兜底：若 token 预算内一个单元都放不下，则至少回退一个单元。
            // 否则当"单个单元大于重叠预算"时，重叠配置会**静默失效**——
            // 配了 100 token 重叠却一个都不重叠，这种沉默的失效比报错更危险。
            // 前提是当前切片含 2 个以上单元，否则回退会让起点原地踏步导致死循环。
            if (nextStart == end && overlapTokens > 0 && (end - start) >= 2) {
                nextStart = end - 1;
            }
            // 终止性保证：不能原地踏步
            start = (nextStart > start) ? nextStart : end;
        }

        // 过滤过短碎片并连续重编号，保证 chunk_index 从 0 连续递增（对应唯一索引）
        List<TextChunk> result = new ArrayList<>(rawChunks.size());
        for (TextChunk chunk : rawChunks) {
            if (chunk.content().trim().length() < properties.getMinContentChars()) {
                continue;
            }
            result.add(new TextChunk(result.size(), chunk.content(),
                    chunk.charStart(), chunk.charEnd(), chunk.tokenCount()));
        }
        log.debug("切片完成 | 原文长度={} | 单元数={} | 切片数={}", text.length(), units.size(), result.size());
        return result;
    }

    /**
     * 把全文切成语义完整的原子单元。
     *
     * @param text        全文
     * @param maxTokens   单个单元的 token 上限
     * @return 原子单元列表（按原文顺序，偏移连续）
     */
    private List<Unit> splitIntoUnits(String text, int maxTokens) {
        List<Unit> units = new ArrayList<>();
        int lineStart = 0;
        for (int i = 0; i <= text.length(); i++) {
            boolean atEnd = (i == text.length());
            if (atEnd || text.charAt(i) == '\n') {
                if (i > lineStart) {
                    appendParagraph(text, lineStart, i, maxTokens, units);
                }
                lineStart = i + 1;
            }
        }
        return units;
    }

    /**
     * 处理一个段落：够短就整体成为一个单元，否则按句切分。
     *
     * @param text      全文
     * @param from      段落起始偏移
     * @param to        段落结束偏移（不含）
     * @param maxTokens 单元 token 上限
     * @param units     结果容器
     */
    private void appendParagraph(String text, int from, int to, int maxTokens, List<Unit> units) {
        String paragraph = text.substring(from, to);
        if (TokenEstimator.estimate(paragraph) <= maxTokens) {
            units.add(new Unit(paragraph, from, to, TokenEstimator.estimate(paragraph)));
            return;
        }
        int sentenceStart = from;
        for (int i = from; i < to; i++) {
            if (SENTENCE_ENDINGS.indexOf(text.charAt(i)) < 0) {
                continue;
            }
            // 连续的句末标点（如 "……。" 或 "?!"）跟随当前句
            int lastPunctuation = i;
            while (lastPunctuation + 1 < to
                    && SENTENCE_ENDINGS.indexOf(text.charAt(lastPunctuation + 1)) >= 0) {
                lastPunctuation++;
            }
            appendSentence(text, sentenceStart, lastPunctuation + 1, maxTokens, units);
            sentenceStart = lastPunctuation + 1;
            i = lastPunctuation;
        }
        if (sentenceStart < to) {
            appendSentence(text, sentenceStart, to, maxTokens, units);
        }
    }

    /**
     * 处理一个句子：够短就成为一个单元，否则按字符硬切兜底。
     *
     * @param text      全文
     * @param from      起始偏移
     * @param to        结束偏移（不含）
     * @param maxTokens 单元 token 上限
     * @param units     结果容器
     */
    private void appendSentence(String text, int from, int to, int maxTokens, List<Unit> units) {
        String sentence = text.substring(from, to);
        if (sentence.isBlank()) {
            return;
        }
        int tokens = TokenEstimator.estimate(sentence);
        if (tokens <= maxTokens) {
            units.add(new Unit(sentence, from, to, tokens));
            return;
        }
        // 无标点超长文本（例如一整段没有句号的 OCR 结果）按字符硬切：
        // 硬切长度取 maxTokens 个字符，可确保 CJK 场景下也不会超过 token 上限
        int hardLimitChars = Math.max(1, maxTokens);
        int cursor = from;
        while (cursor < to) {
            int next = Math.min(cursor + hardLimitChars, to);
            String piece = text.substring(cursor, next);
            int pieceTokens = TokenEstimator.estimate(piece);
            if (!piece.isBlank()) {
                units.add(new Unit(piece, cursor, next, pieceTokens));
            }
            cursor = next;
        }
    }

    /**
     * 从指定单元开始贪心装箱，返回结束单元下标（不含）。
     *
     * @param units        单元列表
     * @param start        起始单元下标
     * @param targetTokens 目标 token 数
     * @return 结束单元下标（不含）；保证大于 {@code start}
     */
    private int packFrom(List<Unit> units, int start, int targetTokens) {
        int end = start;
        int tokenSum = 0;
        while (end < units.size() && tokenSum + units.get(end).tokens() <= targetTokens) {
            tokenSum += units.get(end).tokens();
            end++;
        }
        if (end == start) {
            // 单个单元已超过目标（理论上 splitIntoUnits 已保证不会发生，这里仅兜底），
            // 必须至少装入一个单元，否则会产出空切片并导致起点无法前进
            end = start + 1;
        }
        return end;
    }

    /**
     * 由单元区间构建切片，正文直接取自原文以保证偏移不变式。
     *
     * @param index 切片序号
     * @param text  全文
     * @param units 单元列表
     * @param from  起始单元下标（含）
     * @param to    结束单元下标（不含）
     * @return 切片
     */
    private TextChunk buildChunk(int index, String text, List<Unit> units, int from, int to) {
        int charStart = units.get(from).start();
        int charEnd = units.get(to - 1).end();
        // 直接切原文而非拼接单元：保证 content 与 [charStart, charEnd) 严格一致
        String content = text.substring(charStart, charEnd);
        return new TextChunk(index, content, charStart, charEnd, TokenEstimator.estimate(content));
    }

    /**
     * 原子单元：一段语义完整的文本及其在全文中的偏移。
     *
     * @param text   单元文本
     * @param start  起始偏移（含）
     * @param end    结束偏移（不含）
     * @param tokens 估算 token 数
     */
    private record Unit(String text, int start, int end, int tokens) {
    }
}
