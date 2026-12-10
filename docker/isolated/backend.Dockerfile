FROM eclipse-temurin:17-jre-jammy
WORKDIR /app

# 【P5-01】必须 DEBIAN_FRONTEND=noninteractive：tzdata 的 postinst 会弹交互式时区选择，
# 没有 TTY 时它会一直等标准输入，表现为"卡在 apt 阶段直到构建超时"（踩过一次）。
RUN DEBIAN_FRONTEND=noninteractive apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends tzdata curl \
    && ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone \
    && rm -rf /var/lib/apt/lists/*

RUN groupadd -r kb && useradd -r -g kb -d /app -s /usr/sbin/nologin kb
COPY backend/target/kb-backend-*.jar app.jar
# 【P4-06】死信 CSV 兜底导出目录：必须在这里建好并 chown，
# 否则 compose 把命名卷挂到这个路径时，卷会以 root:root 755 初始化，
# 容器以 kb 用户运行，写文件直接 FileSystemException（只报路径，看不出是权限）。
# 【P4-08】模型缓存目录同理：命名卷 rag-dev-models 首次挂载会继承这里的属主，
# 不提前建好就会 root:root，下载器写 *.tmp 直接 AccessDenied。
RUN mkdir -p /app/data/outbox-backup /app/data/models

# 【P5-01】离线模型内置开关（默认 0 = 与 P4-08 完全一致：空目录 + 命名卷 + 首启下载）
#   0：只把目录建出来，模型由卷挂载或下载获得（仓库不提交模型二进制）
#   1：把 docker/isolated/models/ 里预置的模型一起打进镜像，适合无外网演示
#
# ⚠ ARG 必须紧贴在使用它的层之前声明：写在文件顶部会让"改 MODEL_BUNDLE"把
#   apt / jar 等所有后续层一起判脏，一次开关切换要重装 apt（实测多花 3~5 分钟）。
ARG MODEL_BUNDLE=0

# 【P5-01】预置模型目录（只放 README/.gitkeep 时这一步等于空操作）。
# 单独一层：model bundle 变化不会让 jar 层缓存失效。
COPY docker/isolated/models/ /app/data/models/
RUN if [ "$MODEL_BUNDLE" != "1" ]; then \
        find /app/data/models -mindepth 1 -delete; \
    fi \
    && chown -R kb:kb /app
USER kb

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=12 \
    CMD curl -fs http://127.0.0.1:8080/api/health/ping || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Djava.security.egd=file:/dev/./urandom", "-jar", "/app/app.jar"]
