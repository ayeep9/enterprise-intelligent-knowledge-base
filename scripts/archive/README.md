# 归档工具（本轮不交付、不执行）

## `nacos-rag-config-migrate.sh`（未落地）

**定位**：远期把检索相关配置从本地 YAML 托管到 Nacos 时的可选迁移工具——读取当前生效的
`app.rag.*` / `kb.rag.*` 配置，按 dataId 拆成 `kb-rag-*.yml` 并推送到 Nacos。

**为什么本轮不写**：P4-05 的任务边界只有三项遗留（迁移日志、死信 TTL、告警规则）。
配置托管属于运维侧的一次性动作，且底座已预置 `@RefreshScope` 与 `spring.config.import`
的 `optional:nacos:` 通道（`application-dev.yml` / `application-isolated.yml` 里 5 个
dataId 均已声明为 optional），真正切换时**手写几份 yml 比跑一个脚本更可控**：
- 配置量小（`kb.rag.retrieval.*`、`kb.rag.redis.*`、`kb.rag.cache.*`、`kb.rag.route.*`、`kb.rag.rerank-strategy.*`）；
- 每份都要人工确认默认值语义（例如 `mode` 用包装类型区分"未配置"）；
- 脚本自动生成容易把 `@Deprecated` 的旧键也一并推上去，反而延长旧前缀寿命。

**真要做时的手工路径**（无需脚本）：

```bash
# 1. 导出当前生效配置（只读端点，脱敏后的快照）
curl -s http://127.0.0.1:8080/actuator/rag/rerank-config
curl -s http://127.0.0.1:8080/actuator/rag/route
curl -s http://127.0.0.1:8080/actuator/rag/cache-config

# 2. 按 dataId 写成 yml（参考 docker/isolated/nacos/ 下的样例）
# 3. 推送
curl -X POST "http://127.0.0.1:8848/nacos/v1/cs/configs" \
  -d "dataId=kb-rag-rerank.yml&group=DEFAULT_GROUP&type=yaml" --data-urlencode "content@kb-rag-rerank.yml"

# 4. 校验：端点里的 loadedAt / refreshSuccessCount 应该变化，业务查询无需重启
```

**风险提醒**：系统环境变量优先级高于 Nacos（compose 里 `KB_RAG_*` 一旦启用就会挡掉热更新），
切换前必须确保 `docker/isolated/.env` 里对应的键保持注释状态。
