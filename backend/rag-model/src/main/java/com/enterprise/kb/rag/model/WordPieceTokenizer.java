package com.enterprise.kb.rag.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 【P4-08】WordPiece 分词器（读 {@code vocab.txt}）。
 *
 * <p>规则与 BERT 系一致：小写化 → 按空白与标点切分 → 贪心最长前缀匹配 → 未登录词用 {@code [UNK]}。
 * 中文按字切（BGE-M3 的 sentencepiece 词表也是按字/子词），因此中文场景不会退化成整句 OOV。</p>
 *
 * <p><b>为什么必须文件驱动</b>：sentencepiece 词表无法凭空生成，HuggingFace 在构建环境不可达，
 * 只能由运维/演示环境把 {@code vocab.txt} 与模型一起放进缓存目录。缺词表时健康状态是 DOWN，
 * 而不是"静默用随机 id 推理出垃圾向量"。</p>
 *
 * @author 企业智能知识库项目组
 */
public class WordPieceTokenizer implements TextTokenizer {

    private static final long CLS = 101L;

    private static final long SEP = 102L;

    private static final long UNK = 100L;

    private static final int MAX_CHARS_PER_WORD = 100;

    private final Map<String, Long> vocab;

    private WordPieceTokenizer(Map<String, Long> vocab) {
        this.vocab = vocab;
    }

    /**
     * 从词表文件加载。
     *
     * @param path vocab.txt 路径
     * @return 分词器
     * @throws IOException 读取失败
     */
    public static WordPieceTokenizer load(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        Map<String, Long> vocab = new HashMap<>(Math.max(16, lines.size() * 2));
        long id = 0L;
        for (String line : lines) {
            String token = line.strip();
            if (!token.isEmpty() && !vocab.containsKey(token)) {
                vocab.put(token, id);
            }
            id++;
        }
        return new WordPieceTokenizer(vocab);
    }

    @Override
    public long[] encode(String text, int maxLen) {
        int limit = maxLen <= 0 ? 512 : maxLen;
        List<Long> ids = new ArrayList<>();
        ids.add(CLS);
        for (String piece : basicTokenize(text)) {
            if (ids.size() >= limit - 1) {
                break;
            }
            ids.addAll(wordPiece(piece));
        }
        while (ids.size() > limit - 1) {
            ids.remove(ids.size() - 1);
        }
        ids.add(SEP);
        long[] out = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            out[i] = ids.get(i);
        }
        return out;
    }

    @Override
    public long[] encodePair(String query, String passage, int maxLen) {
        int limit = maxLen <= 0 ? 512 : maxLen;
        List<Long> ids = new ArrayList<>();
        ids.add(CLS);
        long[] queryIds = encode(query, Math.max(4, limit / 2));
        // 去掉 encode() 自带的首尾特殊符号，再拼装 [CLS] query [SEP] passage [SEP]
        for (int i = 1; i < queryIds.length - 1 && ids.size() < limit - 2; i++) {
            ids.add(queryIds[i]);
        }
        ids.add(SEP);
        long[] passageIds = encode(passage, Math.max(4, limit - ids.size() - 1));
        for (int i = 1; i < passageIds.length - 1 && ids.size() < limit - 1; i++) {
            ids.add(passageIds[i]);
        }
        ids.add(SEP);
        long[] out = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            out[i] = ids.get(i);
        }
        return out;
    }

    @Override
    public String name() {
        return "wordpiece";
    }

    /** 词表大小 */
    public int vocabSize() {
        return vocab.size();
    }

    private List<String> basicTokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder buffer = new StringBuilder();
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (Character.isWhitespace(ch)) {
                flush(tokens, buffer);
            } else if (isCjk(ch)) {
                flush(tokens, buffer);
                tokens.add(String.valueOf(ch));
            } else if (isPunctuation(ch)) {
                flush(tokens, buffer);
                tokens.add(String.valueOf(ch));
            } else {
                buffer.append(ch);
            }
        }
        flush(tokens, buffer);
        return tokens;
    }

    private void flush(List<String> tokens, StringBuilder buffer) {
        if (buffer.length() > 0) {
            tokens.add(buffer.toString());
            buffer.setLength(0);
        }
    }

    private List<Long> wordPiece(String word) {
        List<Long> ids = new ArrayList<>(2);
        if (word.length() > MAX_CHARS_PER_WORD) {
            ids.add(UNK);
            return ids;
        }
        int start = 0;
        while (start < word.length()) {
            int end = word.length();
            Long matched = null;
            while (start < end) {
                String sub = word.substring(start, end);
                String candidate = start > 0 ? "##" + sub : sub;
                Long id = vocab.get(candidate);
                if (id != null) {
                    matched = id;
                    break;
                }
                end--;
            }
            if (matched == null) {
                ids.add(UNK);
                return ids;
            }
            ids.add(matched);
            start = end;
        }
        return ids;
    }

    private boolean isCjk(char ch) {
        return Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN;
    }

    private boolean isPunctuation(char ch) {
        return !Character.isLetterOrDigit(ch) && !Character.isWhitespace(ch) && !isCjk(ch);
    }
}
