# ===================================================================
# 后端镜像（多阶段构建）
#
#   阶段1  builder：用 Maven 镜像编译打包。之所以把源码整包放进镜像里编译，
#                   是为了"一条命令构建出可运行镜像"，不要求宿主机装 JDK/Maven。
#   阶段2  runtime：只带 JRE + jar，镜像体积与攻击面都小得多。
#
# 构建：docker compose -f deploy/docker-compose.yml build backend
# 说明：依赖下载在容器内进行（首次约 2-4 分钟），后续可复用层缓存与 BuildKit 缓存。
#       ★ 离线/内网环境：先在宿主机执行 mvn -B -ntp -DskipTests package，
#         再用 backend/Dockerfile.local（只 COPY 现成 jar）构建。
# ===================================================================
FROM maven:3.9-eclipse-temurin-17-alpine AS builder
WORKDIR /build

# [优化1] 创建 .m2 目录并写入 Maven 配置：容器内直连中央仓库经常超时，
#         这里把依赖与插件仓库统一镜像到阿里云公共仓库（配置见 docker/maven-settings.xml）。
RUN mkdir -p /root/.m2/repository
COPY docker/maven-settings.xml /root/.m2/settings.xml

# 先只拷 pom 拉依赖：源码变动时这一层能命中缓存，避免每次重新下载依赖
COPY pom.xml .
# [优化2] 把本地仓库挂成 BuildKit 缓存：跨构建复用已下载依赖（改一行源码不必重下依赖），
#         构建耗时从"每次重下"降为"命中缓存"。
#         注意缓存只挂 repository 子目录：settings.xml 仍在镜像层里，
#         若把缓存挂在 /root/.m2 会把 settings.xml 整个遮住，导致阿里云镜像源失效。
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -ntp -DskipTests dependency:go-offline

COPY src ./src
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -ntp -DskipTests package

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

# 时区与字体：容器默认 UTC，日志时间与业务时间会对不上；字体缺失会让 Tika 处理
# 某些文档时报字体相关告警。这里只装最小集合（tzdata）。
RUN apk add --no-cache tzdata curl \
    && cp /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone

# 以非 root 运行：容器逃逸后的影响面更小
RUN addgroup -S kb && adduser -S kb -G kb
COPY --from=builder /build/target/kb-backend-*.jar app.jar
RUN chown -R kb:kb /app
USER kb

EXPOSE 8080

# 健康检查用后端自己的探活接口（阶段1 交付，无鉴权）
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=10 \
    CMD curl -fs http://127.0.0.1:8080/api/health/ping || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Djava.security.egd=file:/dev/./urandom", "-jar", "/app/app.jar"]
