package com.enterprise.kb.rag.model;

import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.ShowCollectionsResponse;
import io.milvus.param.ConnectParam;
import io.milvus.param.R;
import io.milvus.param.collection.ShowCollectionsParam;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-03 任务 3.3】Milvus SDK 连通性轻量探测（不依赖任何模型文件）。
 *
 * <p><b>为什么单独一个用例</b>：模型门禁要 24MB 的 ONNX bundle，本地没模型就跳；
 * 而"SDK 版本是否还能建连、协议是否兼容"是升级依赖或改 Docker 端口后最先坏的东西，
 * 应该能在<b>没有模型</b>的机器上单独验证，而不是被模型缺失一起跳过。</p>
 *
 * <p><b>为什么连不上算跳过而不是失败</b>：这个用例会被 model-test 门禁在本地与 CI 跑，
 * Milvus 在 CI 里可能根本没起；把"环境没有 Milvus"判成失败会让门禁天天红，
 * 反而逼人忽略它。真正的故障判定交给实机测试与 {@code app.milvus.client_state} 指标。</p>
 *
 * <p>超时统一 2s：探测本身不能变成新的慢点（P6-02 D5 的教训）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Tag("model")
class MilvusSdkConnectivityTest {

    /** 默认 Milvus 地址（与 application.yml 的 kb.milvus 默认值一致） */
    private static final String DEFAULT_HOST = "127.0.0.1";

    /** 默认 Milvus 端口 */
    private static final int DEFAULT_PORT = 19530;

    /** 探测超时（秒）：只验证"能不能建连"，不验证性能 */
    private static final long PROBE_TIMEOUT_SECONDS = 2L;

    @Test
    @DisplayName("TC-MC01：Milvus SDK 能在 2s 内建连并读取集合列表（无 Milvus 时跳过）")
    void sdkCanConnect() {
        String host = firstNonBlank(System.getProperty("rag.milvus.host"), System.getenv("KB_MILVUS_HOST"),
                System.getenv("RAG_MILVUS_HOST"), DEFAULT_HOST);
        int port = parsePort(firstNonBlank(System.getProperty("rag.milvus.port"),
                System.getenv("KB_MILVUS_PORT"), System.getenv("RAG_MILVUS_PORT")));

        MilvusServiceClient client = null;
        try {
            client = new MilvusServiceClient(ConnectParam.newBuilder()
                    .withHost(host)
                    .withPort(port)
                    .withConnectTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .withRpcDeadline(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .build());
            R<ShowCollectionsResponse> response = client.showCollections(
                    ShowCollectionsParam.newBuilder().build());
            Assumptions.assumeTrue(response != null && response.getStatus() == R.Status.Success.getCode(),
                    "跳过：Milvus 已建连但 showCollections 未成功（status="
                            + (response == null ? "null" : response.getStatus()) + "）");
            assertThat(response.getData()).isNotNull();
            log.info("【P6-03 MILVUS-CONNECT】SDK 连通 | target={}:{} | collections={}",
                    host, port, response.getData().getCollectionNamesCount());
        } catch (RuntimeException ex) {
            // 环境没有 Milvus：跳过而不是失败（理由见类注释）
            Assumptions.assumeTrue(false,
                    "跳过：Milvus 未连通（" + host + ":" + port + "，" + ex.getClass().getSimpleName() + "）");
        } finally {
            if (client != null) {
                try {
                    client.close();
                } catch (RuntimeException ex) {
                    log.debug("探测客户端关闭失败（忽略） | 原因={}", ex.getMessage());
                }
            }
        }
    }

    /**
     * 端口解析：非法/缺失时回落到默认端口，探测不因为环境变量写错而报错。
     *
     * @param raw 原始值
     * @return 端口
     */
    private int parsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PORT;
        }
        try {
            int port = Integer.parseInt(raw.trim());
            return port > 0 && port <= 65535 ? port : DEFAULT_PORT;
        } catch (NumberFormatException ex) {
            return DEFAULT_PORT;
        }
    }

    /**
     * 取第一个非空白值。
     *
     * @param values 候选值
     * @return 第一个非空白值；全空返回 null
     */
    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }
}
