# 企业智能知识库系统 · 前端

Vue 3 + TypeScript + Vite + Element Plus + Pinia + Axios 的后台管理前端，作为**独立工程**放在 `frontend/`，
不参与后端构建，也不改动后端任何代码。

- **当前阶段**：阶段 9 —— 登录 / 知识库管理 / 文档管理 / 问答对话四个页面
- **后端**：Spring Boot 3.5（`backend/`），接口统一前缀 `/api`，统一响应体 `{code,message,data,traceId,timestamp}`

---

## 一、快速开始

### 1. 启动后端（否则页面只能看到 mock 数据）

```powershell
# 依赖服务（MySQL / MinIO / Milvus / Redis）
cd D:\C_Userfiles\desktop\DSH\enterprise-intelligent-knowledge-base
powershell -ExecutionPolicy Bypass -File scripts\check-env.ps1

# 后端
cd backend
mvn spring-boot:run          # http://localhost:8080
```

### 2. 启动前端

```powershell
cd frontend
npm install                  # 首次
npm run dev                  # http://localhost:5173
```

Vite 已把 `/api` 代理到 `http://localhost:8080`（见 `vite.config.ts`），因此前端代码里直接写 `/api/xxx`，无需处理跨域。

### 3. 登录

内置账号（后端 `db/02-init-data.sql` 种子数据）：

| 账号 | 密码 | 角色 | 权限 |
|---|---|---|---|
| `admin` | `123456` | ROLE_ADMIN | 22 项（含 kb:create / kb:delete / kb:member:manage / doc:parse） |
| `viewer` | `123456` | ROLE_KB_VIEWER | 7 项（只读：kb:list / kb:search / doc:list / chat:ask） |

用 `viewer` 登录可以直观验证**按钮级权限**：知识库页的"新建/编辑/删除/成员权限"会直接不渲染。

### 4. 无后端预览 UI（mock 模式）

```powershell
npm run dev:mock             # 等价于 VITE_MOCK_ENABLED=true，把所有请求交给 src/mock 作答
```

mock 模式的特点：

- 不引入任何新依赖：通过替换 axios 的 adapter 实现，复用同一条 `api/*.ts` 调用链；
- 覆盖四个页面的全部接口，包括"解析中 → 解析成功"的进度模拟（触发解析后约 2.5 秒变为成功）；
- **未覆盖的接口会明确报错**，而不是静默返回空数据；
- 关掉 mock（默认）即完全回到真实后端，业务代码零改动；生产构建里 mock 代码会被整体摇掉。

---

## 二、目录结构

```
frontend/
├── .env.development         开发环境变量（API 前缀 / mock 开关 / 429 退避参数）
├── .env.mock                mock 预览模式的环境变量（npm run dev:mock）
├── env.d.ts                 环境变量与 .vue 的类型声明
├── vite.config.ts           @ 别名 + /api 代理到 8080
└── src/
    ├── api/                 接口层：与后端模块一一对应
    │   ├── request.ts       统一响应体解包、令牌注入、429 退避重试、401 跳登录、错误提示去重
    │   ├── auth.ts          登录 / 当前用户 / 退出
    │   ├── knowledgebase.ts 知识库与成员（⚠️ 后端接口未交付，见第四节）
    │   ├── document.ts      文档上传 / 分页 / 解析状态 / 向量化 / 删除 / 下载
    │   ├── chat.ts          会话 CRUD / 提问 / 消息 / 查询日志
    │   └── health.ts        后端连通性自检
    ├── components/
    │   ├── base/            基础组件（无业务语义，可复用）
    │   │   ├── PageHeader.vue    页面标题栏
    │   │   ├── EmptyState.vue    空状态
    │   │   └── StatusTag.vue     状态标签
    │   └── business/        业务组件（含具体业务语义，供页面组装）
    │       ├── kb/               KbFormDialog、KbMemberDialog
    │       ├── document/         DocumentUploadDialog、DocumentTable
    │       └── chat/             ConversationList、MessageList、AgentTraceDrawer、ChatInput
    ├── layout/              BasicLayout（侧边栏 + 顶栏 + 用户下拉）、BlankLayout（登录页）
    ├── mock/                mock 适配器与假数据（仅预览用）
    ├── router/              路由表 + 登录守卫 + 权限守卫
    ├── stores/              Pinia：app（连通性）、user（令牌/权限）、chat（会话/消息流）
    ├── types/               与后端 DTO 一一对应的类型定义
    ├── utils/               展示格式化（时间/大小/耗时/分值/截断）
    └── views/               四个页面 + 首页
```

**组件拆分原则**：`base` 只做"与业务无关的通用呈现"，`business` 封装具体业务语义；
接口调用一律放在页面（或 store）里，业务组件只负责展示与事件上抛，避免请求散落在展示层。

---

## 三、四个页面与后端接口对应关系

| 页面 | 路径 | 后端接口 |
|---|---|---|
| 登录页 | `/login` | `POST /api/auth/login`、`GET /api/auth/me`、`POST /api/auth/logout` |
| 知识库列表页 | `/knowledge-base` | `GET/POST /api/knowledge-bases`、`PATCH/DELETE /api/knowledge-bases/{id}`、`GET/POST /api/knowledge-bases/{id}/members`、`PATCH/DELETE /api/knowledge-bases/{id}/members/{memberId}`（阶段10 已交付真接口，见第四节） |
| 文档管理页 | `/document` | `GET /api/documents`、`POST /api/documents/upload/simple`、`GET /api/documents/{id}/parse-status`、`POST /api/documents/{id}/parse`、`POST /api/vector/documents/{id}/vectorize`、`DELETE /api/documents/{id}`、`GET /api/documents/{id}/download-url` |
| 问答对话页 | `/chat` | `POST /api/chat/ask`、`GET/POST/PATCH/DELETE /api/chat/sessions`、`DELETE /api/chat/sessions/{id}/messages`、`GET /api/chat/sessions/{id}/messages` |

### ID 精度（雪花ID必须是"字符串安全"的）

后端主键是 19 位雪花ID（如 `2102625088247123970`），**超过 JS 的 `Number.MAX_SAFE_INTEGER`**
（`9007199254740991`）。若直接 `JSON.parse`，精度在解析瞬间就丢了（`...123970` → `...124000`），
前端再把该 ID 传回后端，就变成"另一个不存在的ID"——**实测症状：新建知识库打开成员弹窗报「知识库不存在」**
（接口与 SQL 都正确，问题全在浏览器侧）。

因此约定：

1. `api/request.ts` 覆盖了 axios 的 `transformResponse`，在解析前把超出安全范围、且位于**字符串外部**的
   数字字面量改写为字符串（`parsePreservingBigIntegers`）；
2. 所有 ID 字段统一用 `types/api.ts` 的 **`SnowflakeId = string | number`** 表达：
   初始化数据的小 ID（1、2）是 `number`，雪花ID是 `string`，**ID 一律当不透明标识透传**，
   不要做数值运算，也不要用 `===` 跨来源比较（必要时 `String(a) === String(b)`）；
3. 新增接口/类型时，凡后端 `Long` 主键字段都必须用 `SnowflakeId`，不要写 `number`。

### 权限控制（两层）

1. **页面级**：路由 `meta.permission`，在 `router/index.ts` 的全局守卫里校验，缺权限时拒绝跳转并提示；
2. **按钮级**：`useUserStore().hasPermission(code)` 控制显隐（如 `kb:create`、`doc:parse`、`doc:delete`）。

权限码全部来自后端 `GET /api/auth/me` 返回的 `permissions`，**前端不硬编码角色**。

### 限流（HTTP 429）处理

后端限流响应为 **HTTP 429** + `Retry-After` 头 + 统一响应体（`code=10006`）——这是全项目唯一不使用 200 的接口。
前端分两层处理：

1. **全局层**（`api/request.ts`）：读取 `Retry-After`，等待时间不超过 `VITE_RETRY_MAX_WAIT_SECONDS`（默认 5 秒）
   时自动退避重试（最多 `VITE_RETRY_MAX_ATTEMPTS` 次），并提示"将在 N 秒后自动重试"；
   **等待时间过长时不自动重试**，只提示"N 秒后可重试"——否则页面会静默挂起几十秒，看起来像卡死。
2. **页面层**（对话页）：捕获业务码 `10006`，在对话区上方给出可见提示条与"重试上一条提问"按钮，
   并在对话流中留一条被限流记录（只弹一次 toast 容易被忽略）。

---

## 四、知识库页面的接口契约（阶段10 已交付，与后端逐条对齐）

阶段9 做前端时，后端 `knowledgebase` 模块**只有实体 / Mapper / `KbMembershipService`，没有 REST 接口**，
因此当时这页由 `src/mock` 提供数据，前端先行确定契约。**阶段10 已按同一契约补齐后端接口**（关闭 F-1），
`VITE_MOCK_ENABLED` 默认为 `false`，页面直接走真实接口、**前端代码无需改动**：

| 方法 | 路径 | 权限点 | 说明 |
|---|---|---|---|
| GET | `/api/knowledge-bases` | `kb:list` | 我可见的知识库（公开的 + 自己拥有的 + 被授权的） |
| POST | `/api/knowledge-bases` | `kb:create` | 创建（当前用户即 owner），body：`{name, description, visibility}` |
| PUT/PATCH | `/api/knowledge-bases/{id}` | `kb:update` | 修改名称/描述/可见性（仅 owner 或 ADMIN 成员） |
| DELETE | `/api/knowledge-bases/{id}` | `kb:delete` | 删除（仅 owner；级联清理文档/切片/向量与成员） |
| GET | `/api/knowledge-bases/{id}/members` | `kb:member:manage` | 成员列表（**知识库存在但无成员 → 返回空数组，不是 30001**） |
| POST | `/api/knowledge-bases/{id}/members` | `kb:member:manage` | 新增成员，body：`{subjectType: 'USER'\|'ROLE', subjectId, perm}` |
| PATCH | `/api/knowledge-bases/{id}/members/{memberId}` | `kb:member:manage` | 调整权限级别，body：`{perm}` |
| DELETE | `/api/knowledge-bases/{id}/members/{memberId}` | `kb:member:manage` | 移除成员 |

响应结构沿用统一响应体；权限级别取值 `READ / WRITE / ADMIN`，主体类型 `USER / ROLE`
（与 `KbMember` 实体常量一致）。

> 成员选择器说明：当前主体ID 用数字输入。待上述接口落地后，建议改为用户/角色选择器，
> 数据源可直接复用既有的 `GET /api/system/users` 与 `GET /api/system/roles`。

---

## 五、常用命令

| 命令 | 说明 |
|---|---|
| `npm run dev` | 开发服务（真实后端 + `/api` 代理），http://localhost:5173 |
| `npm run dev:mock` | mock 预览模式（无需后端） |
| `npm run type-check` | `vue-tsc --noEmit` 类型检查 |
| `npm run build` | 类型检查 + 生产构建到 `dist/`（阶段 10 交给 Nginx 托管） |
| `npm run preview` | 预览构建产物，http://localhost:4173 |

---

## 六、已知限制

| # | 限制 | 说明 |
|---|---|---|
| 1 | 知识库 CRUD 走 mock | 后端接口未交付，契约见第四节；页面已标注 Mock 模式 |
| 2 | 成员选择器是数字输入 | 需用户/角色列表接口落地后再换成选择器 |
| 3 | 大文件分片上传未接入 | 前端只用简单上传（`upload/simple`，单文件 ≤50MB）；分片上传接口阶段 3 已交付，按需接入 |
| 4 | 无前端自动化测试 | 本阶段用"无头浏览器渲染 + 真实输入点击"做页面自测（见阶段 9 报告），未引入 vitest/Playwright 以免超出需求范围 |
| 5 | 会话消息无虚拟滚动 | 单会话最多 200 条（后端限制），当前量级无需虚拟滚动 |
