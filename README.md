# 企业智能知识库

> 基于 RAG（检索增强生成）的企业内部知识库系统：文档上传解析 → 向量化 → 混合检索 → 多轮问答，配套权限、审计、缓存与可观测能力，可一键容器化部署。

[![Java](https://img.shields.io/badge/Java-17-007396?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Vue](https://img.shields.io/badge/Vue-3.5-42B883?logo=vuedotjs&logoColor=white)](https://vuejs.org/)
[![Milvus](https://img.shields.io/badge/Milvus-2.4-00A1EA)](https://milvus.io/)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

## 特性

- **文档入库**：PDF / Word / Markdown / TXT 解析，递归重叠切片与字偏移溯源，MinIO 对象存储，秒传与覆盖上传。
- **检索增强生成**：Milvus 向量检索 + 关键词检索，RRF 融合排序，ReAct 式多步推理问答，答案引用可回溯到原文片段。
- **模型可插拔**：本地 ONNX BGE 向量模型（默认，数据不出域），OpenAI 兼容 Chat 接口可替换；`rag-model` 以 SPI 方式扩展。
- **企业级治理**：RBAC 权限（管理员 / 普通用户 / 只读）、操作审计、接口限流、敏感信息脱敏、死信补偿。
- **高可用细节**：Milvus 故障快速失败与后台探活自愈、缓存全局开关与降级、检索缓存、异步向量化与重建任务。
- **可观测**：Prometheus 指标（统一 `app_` 前缀）、结构化链路日志、Grafana 看板、告警推送适配层。

## 界面预览

| 登录 | 知识库 |
| --- | --- |
| ![登录](docs/images/01-login.png) | ![知识库](docs/images/02-knowledge-base.png) |

| 文档管理 | 智能问答 |
| --- | --- |
| ![文档](docs/images/03-document.png) | ![问答](docs/images/04-chat.png) |

## 技术栈

| 层次 | 选型 |
| --- | --- |
| 前端 | Vue 3 + TypeScript + Vite + Element Plus + Pinia |
| 后端 | Java 17 + Spring Boot 3.2 + MyBatis-Plus + Spring Security |
| 存储 | MySQL 8、Redis 7、MinIO、Milvus 2.4 |
| 模型 | ONNX Runtime + BGE 本地向量模型；OpenAI 兼容 Chat API |
| 可观测 | Micrometer + Prometheus + Grafana + 结构化日志 |
| 部署 | Docker Compose（MySQL / Redis / MinIO / Milvus / Nacos 可选 / 前后端） |

## 架构

```mermaid
flowchart LR
    U[浏览器 Vue3] -->|HTTPS| N[Nginx]
    N -->|/api| A[app-boot]
    A --> AD[admin-api]
    A --> US[user-api]
    AD --> C[rag-core]
    US --> C
    C --> I[rag-index]
    C --> M[rag-model]
    C --> S[storage-adapter]
    I --> S
    S --> MY[(MySQL)]
    S --> RD[(Redis)]
    S --> MO[(MinIO)]
    S --> MV[(Milvus)]
    A --> O[base-observability]
    O --> P[(Prometheus)]
```

后端为多模块单体，模块间单向依赖、无环：

```text
backend/
├── common-core          # 通用模型、错误码、缓存门面、工具
├── rag-model            # 模型 SPI 与 ONNX/OpenAI 实现
├── storage-adapter      # MySQL / Redis / MinIO / Milvus 适配
├── rag-index            # 解析、切片、向量化、索引任务
├── rag-core             # 检索、RRF、问答编排、缓存
├── base-observability   # 指标、日志、链路、审计、Actuator
├── admin-api            # 管理端接口
├── user-api             # 用户端接口
├── app-boot             # 启动模块与配置
└── pom.xml              # 父 POM（统一版本管理）
frontend/                # Vue3 前端
docker/                  # 容器编排与环境模板
scripts/                 # 部署、自检、运维脚本
```

更详细的设计说明见 [架构说明](docs/00-架构说明.md)。

## 快速开始（Docker Compose）

前置：Docker Desktop（含 Compose v2），建议 8C / 16G 以上内存；首次启动会拉取镜像并构建前后端，约 5–10 分钟。

```bash
git clone https://github.com/ayeep9/enterprise-intelligent-knowledge-base.git
cd enterprise-intelligent-knowledge-base

# 1) 准备环境变量（模板中全部为占位符，按需修改）
cp deploy/.env.example deploy/.env

# 2) 启动
docker compose -f deploy/docker-compose.yml --env-file deploy/.env up -d --build

# 3) 查看状态与日志
docker compose -f deploy/docker-compose.yml ps
docker compose -f deploy/docker-compose.yml logs -f backend
```

启动完成后访问 `http://localhost:8090`。首次启动会初始化数据库与演示账号：

| 账号 | 密码 | 角色 |
| --- | --- | --- |
| `admin` | `123456` | 管理员 |
| `viewer` | `123456` | 只读 |

> 演示账号仅用于本地体验，部署到任何共享环境前请立即修改密码，并在 `deploy/.env` 中替换全部占位符。

接口文档：`http://localhost:8081/swagger-ui/index.html`；健康检查：`http://localhost:8090/actuator/health`（经 Nginx 代理）。

## 本地开发

```bash
# 后端（需本机 MySQL / Redis / MinIO / Milvus，或使用 docker/isolated 编排）
cd backend
mvn -o clean package -DskipTests
java -jar app-boot/target/kb-backend-1.0.0-SNAPSHOT.jar \
  --spring.profiles.active=local

# 前端
cd frontend
npm install
npm run dev
```

后端默认端口 `8080`，前端开发服务器默认 `5173`，通过 Vite 代理访问 `/api`。

## 配置

所有敏感配置通过环境变量注入，仓库内只保留占位符模板：

- `deploy/.env.example`：容器化部署的完整变量清单（数据库、Redis、MinIO、Milvus、Nacos、Grafana 等）。
- `backend/app-boot/src/main/resources/application-example.yml`：Spring Boot 配置模板与变量说明。
- `application-local.yml`、`.env` 等真实配置文件已在 `.gitignore` 中排除。

常用环境变量见 [部署与运维](docs/02-部署与运维.md)。

## 可观测性

- 指标：`GET /actuator/prometheus`，业务指标统一 `app_` 前缀，例如 `app_milvus_client_state_value`、`app_rag_retrieval_cache_switch_total`。
- 看板：`docker/observability/` 提供 Prometheus 抓取配置与 Grafana 看板 JSON。
- 日志：JSON 结构化输出，支持链路 ID 与敏感字段脱敏。
- 告警：内置告警去重、抑制与升级策略，Webhook 适配企业微信等通道（需自行配置地址）。

## 安全说明

- 默认不含任何真实凭据；示例密码、密钥均为占位符。
- 接口鉴权基于 Spring Security + JWT；管理端高危操作需要额外权限并写入审计日志。
- 上传文件类型与大小受限，对象存储使用预签名 URL；查询与导出支持字段脱敏。
- 生产部署请开启 HTTPS、替换默认账号密码、限制 Actuator 端点暴露范围，并按 [部署与运维](docs/02-部署与运维.md) 中的清单逐项加固。

## 许可证

本项目基于 [Apache License 2.0](LICENSE) 开源，第三方依赖声明见 [NOTICE](NOTICE)。
