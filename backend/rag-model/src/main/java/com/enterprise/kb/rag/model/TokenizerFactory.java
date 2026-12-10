package com.enterprise.kb.rag.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 【P4-08】分词器工厂。
 *
 * <p>只在需要时构造：ONNX 客户端是懒加载的，分词器跟着模型一起懒建，避免"没用 ONNX
 * 却在启动时因为词表缺失报错"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class TokenizerFactory {

    private final RagModelProperties properties;

    private final ModelDownloader downloader;

    public TokenizerFactory(RagModelProperties properties, ModelDownloader downloader) {
        this.properties = properties;
        this.downloader = downloader;
    }

    /**
     * 按配置构造分词器。
     *
     * @return 分词器
     * @throws ModelUnavailableException 词表缺失且无法获取
     */
    public TextTokenizer create() {
        RagModelProperties.Onnx onnx = properties.getOnnx();
        if (onnx.simpleTokenizer()) {
            return new SimpleTokenizer(onnx.safeDimension() > 0 ? 30522 : 30522);
        }
        Path vocab;
        try {
            vocab = downloader.ensureVocab(onnx.getVocabFile(), onnx.getVocabUrl());
        } catch (ModelUnavailableException e) {
            // 补一句"还能怎么救"，避免只看到一句"词表缺失"
            throw new ModelUnavailableException(RagModelProperties.PROVIDER_ONNX_EMBEDDING,
                    onnx.getVocabFile(), e.getMessage()
                    + "（把 vocab.txt 放进模型目录、或配置 app.rag.model.onnx.vocab-url，"
                    + "或设置 tokenizer=simple 仅做链路验证）", e);
        }
        try {
            WordPieceTokenizer tokenizer = WordPieceTokenizer.load(vocab);
            log.info("【P4-08 TOKENIZER】WordPiece 词表已加载 | 文件={} | 词表大小={}",
                    vocab.toAbsolutePath(), tokenizer.vocabSize());
            return tokenizer;
        } catch (IOException e) {
            throw new ModelUnavailableException(RagModelProperties.PROVIDER_ONNX_EMBEDDING,
                    onnx.getVocabFile(), "词表读取失败：" + e.getMessage(), e);
        }
    }
}
