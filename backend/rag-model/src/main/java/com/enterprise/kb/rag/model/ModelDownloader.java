package com.enterprise.kb.rag.model;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 【P4-08】模型文件下载与校验。
 *
 * <p><b>三条硬规则</b>：</p>
 * <ol>
 *     <li>{@code download-enabled=false} 时<b>绝不联网</b>——只读本地文件，缺失就让健康状态变 DOWN。
 *         演示环境常用这条做"断网二次启动"验证；</li>
 *     <li>下载先写 {@code .tmp} 再原子 move：避免进程在下载中途被杀后留下半个模型，
 *         下次启动把半个文件当完整模型加载（这种问题极难排查）；</li>
 *     <li>md5 配了就校验，不匹配删文件并抛异常——模型文件损坏时报错，而不是拿坏文件推理。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class ModelDownloader {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 MODEL-DOWNLOAD】";

    private final RagModelProperties properties;

    private final ObjectProvider<RagRetrievalMetrics> metricsProvider;

    private volatile HttpClient httpClient;

    public ModelDownloader(RagModelProperties properties,
                           ObjectProvider<RagRetrievalMetrics> metricsProvider) {
        this.properties = properties;
        this.metricsProvider = metricsProvider;
    }

    @PostConstruct
    void init() {
        RagModelProperties.Onnx onnx = properties.getOnnx();
        log.info("{}模型下载组件就绪 | 缓存目录={} | 允许下载={} | 向量模型={} | 重排模型={}",
                LOG_TAG, onnx.safeModelCacheDir(), onnx.isDownloadEnabled(),
                onnx.getEmbeddingModelFile(), onnx.getRerankModelFile());
    }

    /**
     * 确保模型文件存在。
     *
     * @param fileName 文件名
     * @param url      下载地址（空表示只能本地放置）
     * @param md5      期望 md5（空表示跳过校验）
     * @return 模型文件路径
     * @throws ModelUnavailableException 文件缺失且无法下载、或校验失败
     */
    public Path ensureModel(String fileName, String url, String md5) {
        Path dir = Paths.get(properties.getOnnx().safeModelCacheDir());
        Path target = dir.resolve(fileName);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new ModelUnavailableException(providerOf(fileName), fileName,
                    "模型目录不可创建：" + dir.toAbsolutePath() + "，原因=" + e.getMessage(), e);
        }
        if (Files.isRegularFile(target) && Files.isReadable(target)) {
            if (!verifyMd5(target, md5)) {
                deleteQuietly(target);
                throw new ModelUnavailableException(providerOf(fileName), fileName,
                        "本地模型文件 md5 校验失败，已删除：" + target.toAbsolutePath());
            }
            return target;
        }
        if (!properties.getOnnx().isDownloadEnabled()) {
            throw new ModelUnavailableException(providerOf(fileName), fileName,
                    "模型文件缺失且已关闭自动下载：" + target.toAbsolutePath()
                            + "（放置模型或打开 app.rag.model.onnx.download-enabled）");
        }
        String safeUrl = url == null ? "" : url.trim();
        if (safeUrl.isEmpty()) {
            throw new ModelUnavailableException(providerOf(fileName), fileName,
                    "模型文件缺失且未配置下载地址：" + target.toAbsolutePath());
        }
        return download(safeUrl, target, fileName, md5);
    }

    /** 确保词表文件存在（词表很小，允许与模型同源下载） */
    public Path ensureVocab(String vocabFile, String vocabUrl) {
        Path dir = Paths.get(properties.getOnnx().safeModelCacheDir());
        Path target = dir.resolve(vocabFile);
        if (Files.isRegularFile(target)) {
            return target;
        }
        if (!properties.getOnnx().isDownloadEnabled() || vocabUrl == null || vocabUrl.isBlank()) {
            throw new ModelUnavailableException(RagModelProperties.PROVIDER_ONNX_EMBEDDING, vocabFile,
                    "词表缺失：" + target.toAbsolutePath() + "（BGE-M3 的 vocab.txt 需随模型放置）");
        }
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new ModelUnavailableException(RagModelProperties.PROVIDER_ONNX_EMBEDDING, vocabFile,
                    "模型目录不可创建：" + dir.toAbsolutePath(), e);
        }
        return download(vocabUrl.trim(), target, vocabFile, "");
    }

    /** 校验 md5（md5 为空时直接通过） */
    public boolean verifyMd5(Path path, String md5) {
        String expected = md5 == null ? "" : md5.trim().toLowerCase();
        if (expected.isEmpty()) {
            return true;
        }
        try {
            String actual = md5(path).toLowerCase();
            if (!expected.equals(actual)) {
                log.warn("{}md5 不匹配 | 文件={} | 期望={} | 实际={}", LOG_TAG,
                        path.getFileName(), expected, actual);
                return false;
            }
            return true;
        } catch (IOException e) {
            log.warn("{}md5 计算失败 | 文件={} | 原因={}", LOG_TAG, path.getFileName(), e.getMessage());
            return false;
        }
    }

    private Path download(String url, Path target, String model, String md5) {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        long start = System.currentTimeMillis();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(properties.getOnnx().getDownloadTimeoutMs()))
                    .GET()
                    .build();
            HttpResponse<InputStream> response = client().send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("HTTP " + response.statusCode());
            }
            try (InputStream in = response.body()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            if (!verifyMd5(tmp, md5)) {
                Files.deleteIfExists(tmp);
                throw new IOException("md5 校验失败");
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            long cost = System.currentTimeMillis() - start;
            log.info("{}下载完成 | 模型={} | 文件={} | 大小={}B | 耗时={}ms", LOG_TAG, model,
                    target.toAbsolutePath(), Files.size(target), cost);
            return target;
        } catch (Exception e) {
            deleteQuietly(tmp);
            recordDownloadFail(model);
            log.error("{}下载失败 | 模型={} | 地址={} | 原因={}", LOG_TAG, model, url, e.getMessage());
            throw new ModelUnavailableException(providerOf(model), model,
                    "模型下载失败：" + e.getMessage() + "（地址=" + url + "）", e);
        }
    }

    private HttpClient client() {
        if (httpClient == null) {
            synchronized (this) {
                if (httpClient == null) {
                    httpClient = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofMillis(Math.min(10000L,
                                    properties.getOnnx().getDownloadTimeoutMs())))
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build();
                }
            }
        }
        return httpClient;
    }

    private void recordDownloadFail(String model) {
        RagRetrievalMetrics metrics = metricsProvider.getIfAvailable();
        if (metrics != null) {
            try {
                metrics.recordModelDownloadFail(model);
            } catch (RuntimeException ignored) {
                // 埋点失败不影响主流程
            }
        }
    }

    private String providerOf(String fileName) {
        String name = fileName == null ? "" : fileName.toLowerCase();
        return name.contains("rerank") ? RagModelProperties.PROVIDER_ONNX_RERANK
                : RagModelProperties.PROVIDER_ONNX_EMBEDDING;
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.debug("{}临时文件清理失败 | 文件={}", LOG_TAG, path);
        }
    }

    /** 计算文件 md5 */
    public static String md5(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            try (InputStream in = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("MD5 不可用", e);
        }
    }
}
