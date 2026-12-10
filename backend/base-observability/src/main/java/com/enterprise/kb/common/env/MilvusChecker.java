package com.enterprise.kb.common.env;

import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 【E-06】Milvus 连通性检查器。
 *
 * <p>Milvus 暴露的是 gRPC（HTTP/2）端口，用官方 SDK 探测需要建 channel、拉 collection 列表，
 * 属于"业务就绪"而不是"网络就绪"，且预检阶段引入 SDK 会拉长启动时间。这里只做
 * <b>TCP 三次握手</b>：能建连就说明端口已在监听、容器已完成启动，足够回答"要不要继续启动"。</p>
 *
 * @author 企业智能知识库项目组
 */
public class MilvusChecker extends AbstractHealthChecker {

    /** 组件名 */
    public static final String COMPONENT = "milvus";

    private final String host;

    private final int port;

    /**
     * 构造。
     *
     * @param host           主机
     * @param port           gRPC 端口
     * @param strong         是否强依赖
     * @param retryCount     重试次数
     * @param retryBackoffMs 重试间隔
     */
    public MilvusChecker(String host, int port, boolean strong, int retryCount, long retryBackoffMs) {
        super(COMPONENT, strong, retryCount, retryBackoffMs);
        this.host = host;
        this.port = port;
    }

    @Override
    protected String doCheck(int timeoutMs) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return "tcp connect ok (" + host + ":" + port + ")";
        }
    }
}
