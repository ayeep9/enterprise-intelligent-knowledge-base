# 离线模型预置目录（P5-01）

这个目录**只放说明文件**，模型二进制不进仓库（体积 24MB~300MB，且各自许可不同）。

## 什么时候用

演示/评审机器没有外网时，用「内置模型镜像」代替首启下载：

```powershell
# 1) 把模型文件放到本目录（文件名必须与配置一致）
#    docker/isolated/models/bge-small-zh-v1.5.onnx
#    docker/isolated/models/vocab.txt

# 2) 带构建参数重建镜像（MODEL_BUNDLE=1 才会把文件打进镜像）
$env:MODEL_BUNDLE = "1"
docker compose -f docker/isolated/docker-compose.yml --env-file docker/isolated/.env `
  build backend
docker compose -f docker/isolated/docker-compose.yml --env-file docker/isolated/.env `
  up -d backend
```

不带 `MODEL_BUNDLE=1` 时，构建阶段会把本目录内容删掉，产物与 P4-08 完全一致
（空 `/app/data/models` + 命名卷 `rag-dev-models` + 首启下载）。

## 文件清单与校验口径

> 【P5-02】下表是**校验基线**：`ModelBundleCheckTest`（`-Pmodel-test`）会逐项比对
> 文件名、字节数、md5，任一不符直接测试失败并打印"预期 / 实际 / 路径"，
> 避免"放错模型 → 维度不一致 → 检索才报错"的排障成本。

| 文件 | 来源 | 字节数 | 维度 | 预期 md5 | 说明 |
|---|---|---|---|---|---|
| `bge-small-zh-v1.5.onnx` | hf-mirror `Xenova/bge-small-zh-v1.5` 的 `onnx/model_quantized.onnx` | 24,010,842 | 512 | `acdcad4b8a678c97ee448980d66e969d` | 量化版；`app.rag.model.onnx.dimension` 必须与之对齐 |
| `vocab.txt` | hf-mirror `BAAI/bge-small-zh-v1.5` 的 `vocab.txt` | 109,540 | — | `3b5b76c4aef48ecf8cb3abaafe960f09` | WordPiece 词表，21,127 词 |
| `bge-reranker-v2-mini.onnx`（可选） | Xenova 量化版重排模型 | ~279,301,077 | — | 见下载页 | 只在 `rerank-provider=onnx-bge-rerank-mini` 时需要；本轮不纳入校验 |

### 一条命令跑校验

```bash
# 需要先把上面两个文件放进本目录（或用 -Drag.model.dir 指向别处）
mvn -o test -Pmodel-test -Drag.model.dir=docker/isolated/models
```

模型文件缺失时用例会自动 `Assumptions.assumeTrue` 跳过（离线默认口径不变），
所以 `-Pfast-test` 里永远只看到 1 个 skipped，不会因为没放模型而红。

校验方式（与 `ModelDownloader.verifyMd5` 同一口径）：

```bash
# Linux/macOS
md5sum docker/isolated/models/bge-small-zh-v1.5.onnx
# Windows PowerShell
Get-FileHash docker/isolated/models/bge-small-zh-v1.5.onnx -Algorithm MD5
```

算出的 md5 填到 `RAG_MODEL_ONNX_EMBEDDING_MD5`（可选）。留空表示跳过校验，
但**文件名一定要对**：`RAG_MODEL_ONNX_EMBEDDING_FILE` 写错时应用只会报"模型文件缺失"。

## 不做什么

- 不负责下载（下载由 `ModelDownloader` 负责，受 `download-enabled` 控制）
- 不负责许可合规：不同模型的商用条款请自行确认，仓库不附带任何模型权重
- 不参与运行期挂载：容器里 `/app/data/models` 仍由命名卷 `rag-dev-models` 覆盖，
  所以「内置模型 + 已有旧卷」时，以卷内容为准（卷是空的话会被镜像里的文件补齐吗？不会——
  空命名卷会遮住镜像目录，请先 `docker volume rm rag-dev-models` 或把文件放进卷）

## 基线自动生成（P5-03）

手工抄 md5 容易错，现在由测试直接生成基线表：

```bash
mvn -o test -Pmodel-test -Dtest=ModelBundleCheckTest -Dprint.baseline=true
```

输出 `| 文件 | 字节数 | md5 | 维度 | 说明 |` 的 markdown 表格，直接粘到本文件即可；
该模式**只打印不断言**。日常校验仍是：

```bash
mvn -o test -Pmodel-test -Drag.model.dir=docker/isolated/models
```

校验内容：字节数、md5、以及用真实 ONNX 推理验证维度（`bge-small-zh-v1.5.onnx` = 512）。
文件不存在时用例 `Assumptions.assumeTrue` 跳过，所以 `fast-test` 里那 1 个 `skipped` 是正常现象；
`model` 组已从 `fast-test` 排除（`excludedGroups=integration,model,audit`），日常门禁不依赖二进制。
