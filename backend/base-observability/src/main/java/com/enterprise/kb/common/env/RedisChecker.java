package com.enterprise.kb.common.env;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 【E-06】Redis 连通性检查器。
 *
 * <p>故意<b>不用</b> {@code RedisConnectionFactory}：预检早于 Bean 创建，且 Lettuce 客户端会常驻
 * 连接与线程，探测完还要销毁，反而把启动路径搞复杂。这里直接说 RESP 协议：可选 {@code AUTH} +
 * {@code PING}，收到 {@code +PONG} 即认为就绪——不读业务 key、不写任何数据。</p>
 *
 * @author 企业智能知识库项目组
 */
public class RedisChecker extends AbstractHealthChecker {

    /** 组件名 */
    public static final String COMPONENT = "redis";

    private final String host;

    private final int port;

    private final String password;

    /**
     * 构造。
     *
     * @param host           主机
     * @param port           端口
     * @param password       密码（可为空）
     * @param strong         是否强依赖
     * @param retryCount     重试次数
     * @param retryBackoffMs 重试间隔
     */
    public RedisChecker(String host, int port, String password,
                        boolean strong, int retryCount, long retryBackoffMs) {
        super(COMPONENT, strong, retryCount, retryBackoffMs);
        this.host = host;
        this.port = port;
        this.password = password;
    }

    @Override
    protected String doCheck(int timeoutMs) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            if (password != null && !password.isEmpty()) {
                String authReply = command(writer, reader, "AUTH " + password);
                if (authReply.startsWith("-")) {
                    throw new IllegalStateException("AUTH 失败：" + authReply);
                }
            }
            String reply = command(writer, reader, "PING");
            if (!reply.startsWith("+PONG")) {
                throw new IllegalStateException("PING 返回异常：" + reply);
            }
            return "PING -> PONG";
        }
    }

    /**
     * 发送一条内联命令并读取一行响应。
     *
     * @param writer 输出
     * @param reader 输入
     * @param command 命令
     * @return 响应行
     * @throws Exception IO 异常
     */
    private String command(BufferedWriter writer, BufferedReader reader, String command) throws Exception {
        writer.write(command + "\r\n");
        writer.flush();
        String line = reader.readLine();
        if (line == null) {
            throw new IllegalStateException("连接被对端关闭");
        }
        return line;
    }
}
