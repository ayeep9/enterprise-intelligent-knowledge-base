package com.enterprise.kb.rag.model;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【P4-08】字符级简易分词器。
 *
 * <p>用途：单测与"合成小模型"验证——词表是随机的，只要 id 落在词表范围内，
 * 推理链路就能跑通。它<b>不能</b>替代 BGE-M3 的 sentencepiece 词表，
 * 所以生产默认不开（{@code tokenizer=wordpiece}）。</p>
 *
 * @author 企业智能知识库项目组
 */
public class SimpleTokenizer implements TextTokenizer {

    /** 词表大小（ID 上界） */
    private final int vocabSize;

    public SimpleTokenizer(int vocabSize) {
        this.vocabSize = vocabSize <= 0 ? 30522 : vocabSize;
    }

    @Override
    public long[] encode(String text, int maxLen) {
        int limit = maxLen <= 0 ? 512 : maxLen;
        String safe = text == null ? "" : text;
        List<Long> ids = new ArrayList<>(Math.min(limit, safe.length() + 2));
        ids.add(101L);
        for (int i = 0; i < safe.length() && ids.size() < limit - 1; i++) {
            char ch = safe.charAt(i);
            ids.add((long) (ch % (vocabSize - 1)) + 1);
        }
        ids.add(102L);
        long[] out = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            out[i] = ids.get(i);
        }
        return out;
    }

    @Override
    public long[] encodePair(String query, String passage, int maxLen) {
        String joined = (query == null ? "" : query) + " " + (passage == null ? "" : passage);
        return encode(joined, maxLen);
    }

    @Override
    public String name() {
        return "simple";
    }

    /** 便于测试：把整段字节长度也纳入散列，避免纯字符级碰撞过多 */
    static int fingerprint(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }
}
