# ===================================================================
# 【P4-07】企业微信告警转发器镜像
#
# 为什么单独打包：P4-06 时 relay 靠宿主机 `python scripts/wecom-relay.py` 跑，
# 换台机器/重启终端就断，告警链路"半条命"。放进 compose 后跟 alertmanager
# 一起起停，`--profile monitor up -d` 即整条链路可用。
#
# 构建上下文是仓库根目录（compose 里 context: ../..），因此 COPY 路径从根算。
# 基础镜像用 alpine：relay 只用标准库，不需要 pip 装任何包。
# ===================================================================
FROM python:3.12-alpine

# 不装 pip 包，只保留 python 标准库；显式关掉字节码写入，保持镜像层可复用
ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    TZ=Asia/Shanghai

WORKDIR /app

# 非 root 运行：relay 会监听 19099 并从环境变量读机器人地址，不需要任何特权
RUN addgroup -S relay && adduser -S -G relay relay

COPY scripts/wecom-relay.py /app/wecom-relay.py
COPY deploy/observability/alertmanager/templates/rag-wecom.md.tmpl /app/templates/rag-wecom.md.tmpl

RUN chmod +x /app/wecom-relay.py && chown -R relay:relay /app
USER relay

# 容器内必须监听 0.0.0.0，否则 compose 的端口映射与 healthcheck 都连不上
EXPOSE 19099
ENTRYPOINT ["python", "/app/wecom-relay.py"]
CMD ["--listen", "0.0.0.0:19099", "--template", "/app/templates/rag-wecom.md.tmpl"]
