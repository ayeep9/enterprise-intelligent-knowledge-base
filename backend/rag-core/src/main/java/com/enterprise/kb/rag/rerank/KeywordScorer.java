package com.enterprise.kb.rag.rerank;

import com.enterprise.kb.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 关键词命中度打分。
 *
 * <p><b>为什么向量检索之外还需要它</b>：向量相似度擅长语义，但在两类查询上很弱——</p>
 * <ul>
 *     <li><b>精确实体</b>：条款号（"第三条"）、编号、专有名词、金额。
 *         这类词在语义空间里几乎不携带信息，却往往是用户唯一在意的约束；</li>
 *     <li><b>字面约束</b>：用户明确写出某个词时，通常希望它必须出现。</li>
 * </ul>
 *
 * <p><b>打分方式</b>：加权覆盖率 —— 把查询切成"单字 + 相邻二字组"两类词元，
 * 二字组权重为 2、单字权重为 1，得分 = 命中词元权重之和 / 查询词元权重之和，落在 [0,1]。</p>
 *
 * <p>为什么给二字组更高权重：中文里"年假""报销"这类二字词才是有意义的术语单位，
 * 单字匹配过于宽松（"的""是"也会命中）。两者结合既保留召回宽容度、又保持区分度。
 * 纯用二字组会让稍长的查询覆盖率骤降（"年假有几天"只有"年假"能命中），
 * 纯用单字则几乎每个切片都能拿到高分，失去区分意义。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KeywordScorer {

    /** 单字词元权重 */
    private static final double UNIGRAM_WEIGHT = 1.0;

    /** 相邻二字组词元权重 */
    private static final double BIGRAM_WEIGHT = 2.0;

    /** 完整子串命中才予以奖励的最短长度，避免短查询靠"整串命中"白拿高分 */
    private static final int MIN_EXACT_MATCH_LENGTH = 3;

    private final RagProperties properties;

    /**
     * 计算查询与正文的关键词命中度。
     *
     * @param query   查询文本
     * @param content 切片正文
     * @return 命中度 [0,1]；查询为空或无法切词时返回 0
     */
    public double score(String query, String content) {
        if (query == null || query.isBlank() || content == null || content.isEmpty()) {
            return 0.0;
        }
        Tokens queryTokens = tokenize(query);
        double totalWeight = queryTokens.totalWeight();
        if (totalWeight <= 0.0) {
            return 0.0;
        }
        Tokens contentTokens = tokenize(content);
        double matchedWeight = queryTokens.matchedWeight(contentTokens);
        double coverage = matchedWeight / totalWeight;

        // 完整子串命中额外奖励：用户写的整句原文出现在切片里，是极强的相关信号
        String stripped = query.strip();
        if (stripped.length() >= MIN_EXACT_MATCH_LENGTH && content.contains(stripped)) {
            coverage = Math.min(1.0, coverage + properties.getExactMatchBonus());
        }
        return coverage;
    }

    /**
     * 切词：提取单字与相邻二字组。
     *
     * <p>中文按字符切（无分词器依赖），英数字母按连续串切；标点与空白作为边界。
     * 这样做牺牲了中文分词的准确性，但换来了零依赖、确定性，且对"关键词加权"
     * 这个用途已经足够——真正的语义理解交给向量检索。</p>
     *
     * @param text 文本
     * @return 词元集合
     */
    public Tokens tokenize(String text) {
        Set<String> unigrams = new LinkedHashSet<>();
        Set<String> bigrams = new LinkedHashSet<>();
        StringBuilder cjkRun = new StringBuilder();
        StringBuilder latinRun = new StringBuilder();

        for (int i = 0; i < text.length(); i++) {
            char ch = Character.toLowerCase(text.charAt(i));
            if (isCjk(ch)) {
                flushLatin(latinRun, unigrams);
                cjkRun.append(ch);
            } else if (Character.isLetterOrDigit(ch)) {
                flushCjk(cjkRun, unigrams, bigrams);
                latinRun.append(ch);
            } else {
                flushCjk(cjkRun, unigrams, bigrams);
                flushLatin(latinRun, unigrams);
            }
        }
        flushCjk(cjkRun, unigrams, bigrams);
        flushLatin(latinRun, unigrams);
        return new Tokens(unigrams, bigrams);
    }

    /**
     * 判断是否为 CJK 字符。
     *
     * @param ch 字符
     * @return true 表示按中文处理
     */
    private boolean isCjk(char ch) {
        return (ch >= 0x4E00 && ch <= 0x9FFF)
                || (ch >= 0x3400 && ch <= 0x4DBF)
                || (ch >= 0x3040 && ch <= 0x30FF);
    }

    /**
     * 结束一段中文串，产出单字与相邻二字组。
     *
     * @param run      中文缓冲
     * @param unigrams 单字集合
     * @param bigrams  二字组集合
     */
    private void flushCjk(StringBuilder run, Set<String> unigrams, Set<String> bigrams) {
        if (run.isEmpty()) {
            return;
        }
        String text = run.toString();
        for (int i = 0; i < text.length(); i++) {
            unigrams.add(String.valueOf(text.charAt(i)));
            if (i + 1 < text.length()) {
                bigrams.add(text.substring(i, i + 2));
            }
        }
        run.setLength(0);
    }

    /**
     * 结束一段英文/数字串。
     *
     * @param run      缓冲
     * @param unigrams 单字集合
     */
    private void flushLatin(StringBuilder run, Set<String> unigrams) {
        if (run.isEmpty()) {
            return;
        }
        // 单字符英文（如变量名 a）区分度过低，直接丢弃
        if (run.length() > 1) {
            unigrams.add(run.toString());
        }
        run.setLength(0);
    }

    /**
     * 词元集合及其加权覆盖率计算。
     *
     * @param unigrams 单字/单词集合
     * @param bigrams  相邻二字组集合
     * @author 企业智能知识库项目组
     */
    public record Tokens(Set<String> unigrams, Set<String> bigrams) {

        /**
         * 词元总权重。
         *
         * @return 总权重
         */
        public double totalWeight() {
            return unigrams.size() * UNIGRAM_WEIGHT + bigrams.size() * BIGRAM_WEIGHT;
        }

        /**
         * 计算在另一组词元中命中的加权权重。
         *
         * @param target 目标词元集合
         * @return 命中权重
         */
        public double matchedWeight(Tokens target) {
            double matched = 0.0;
            for (String token : unigrams) {
                if (target.unigrams().contains(token)) {
                    matched += UNIGRAM_WEIGHT;
                }
            }
            for (String token : bigrams) {
                if (target.bigrams().contains(token)) {
                    matched += BIGRAM_WEIGHT;
                }
            }
            return matched;
        }
    }
}
