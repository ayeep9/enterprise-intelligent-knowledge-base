import { AxiosError, type AxiosAdapter, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios'
import service from '@/api/request'
import type { ApiResult } from '@/types/api'
import type { ChatAnswer, ChatSession, QueryLogEntry, QueryLogOverview, StepTrace } from '@/types/chat'
import type { ChunkItem, DocumentItem } from '@/types/document'
import type { KbMember, KnowledgeBase } from '@/types/knowledgebase'
import { createMockState, MOCK_USER, type MockState } from './data'

/**
 * 前端 Mock
 *
 * 实现方式：替换 axios 实例的 adapter，在**请求出网之前**用内存数据作答。
 * 这样做的三点好处：
 *   ① 不引入任何新的依赖（不需要 mock 库）；
 *   ② 复用的是同一条 `api/*.ts` 调用链，页面代码一行都不用改；
 *   ③ 关掉 mock 即完全回到真实后端，不存在"mock 代码混进业务"的风险。
 *
 * 开启方式：`.env.development` 里 `VITE_MOCK_ENABLED=true`（或用 `npm run dev:mock`）。
 * 覆盖范围：四个页面用到的全部接口；未覆盖的接口会返回明确的错误提示，
 * 而不是静默返回空数据——静默空数据最难排查。
 */

const state: MockState = createMockState()

/** 模拟网络延迟（毫秒），让 loading 状态可见 */
const MOCK_DELAY = 180

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

function ok<T>(data: T): ApiResult<T> {
  return { code: 0, message: '成功', data, traceId: `mock-${Date.now().toString(16)}`, timestamp: Date.now() }
}

function buildResponse(
  config: InternalAxiosRequestConfig,
  status: number,
  body: unknown
): AxiosResponse {
  return { data: body, status, statusText: status === 200 ? 'OK' : 'MockError', headers: {}, config, request: {} }
}

/** 业务失败（HTTP 200 + 非 0 业务码），与后端错误约定一致 */
function fail(config: InternalAxiosRequestConfig, code: number, message: string): AxiosResponse {
  return buildResponse(config, 200, { code, message, data: null, timestamp: Date.now() })
}

/** 生成下一个 mock 主键 */
function nextId(): number {
  state.seq += 1
  return 100000 + state.seq
}

/** 当前时间（与后端 LocalDateTime 的序列化格式一致：无时区的 ISO） */
function now(): string {
  return new Date().toISOString().slice(0, 19)
}

/**
 * 读取请求体
 *
 * **注意**：axios 在调用 adapter 之前已经用 `transformRequest` 把 JSON 请求体
 * 序列化成了字符串，所以这里拿到的是 string 而不是对象。
 * 早期版本直接当对象用，表现是"页面能打开、一提交就报网络异常"——
 * 只有真正点过发送按钮才会暴露。
 *
 * @param config 请求配置
 * @returns 解析后的请求体对象（无法解析时返回空对象）
 */
function readBody<T extends object>(config: InternalAxiosRequestConfig): T {
  const raw = config.data
  if (raw === undefined || raw === null) {
    return {} as T
  }
  if (typeof raw === 'string') {
    try {
      return JSON.parse(raw) as T
    } catch {
      return {} as T
    }
  }
  return raw as T
}

// ================================================================ 知识库

/** 知识库列表（mock 全量返回；后端会按可见范围过滤） */
function listKbs(): KnowledgeBase[] {
  return state.kbs.filter((kb) => kb.status === 1)
}

function createKb(config: InternalAxiosRequestConfig): AxiosResponse {
  const body = readBody<{ name: string; description?: string; visibility?: number }>(config)
  const kb: KnowledgeBase = {
    id: nextId(),
    name: body.name,
    description: body.description,
    ownerId: MOCK_USER.id,
    visibility: body.visibility ?? 0,
    docCount: 0,
    chunkCount: 0,
    status: 1,
    createTime: now(),
    updateTime: now()
  }
  state.kbs.unshift(kb)
  return buildResponse(config, 200, ok(kb))
}

function updateKb(config: InternalAxiosRequestConfig, kbId: number): AxiosResponse {
  const kb = state.kbs.find((item) => item.id === kbId)
  if (!kb) {
    return fail(config, 30001, '知识库不存在')
  }
  const body = readBody<Partial<KnowledgeBase>>(config)
  kb.name = body.name ?? kb.name
  kb.description = body.description ?? kb.description
  kb.visibility = body.visibility ?? kb.visibility
  kb.updateTime = now()
  return buildResponse(config, 200, ok(kb))
}

function deleteKb(config: InternalAxiosRequestConfig, kbId: number): AxiosResponse {
  state.kbs = state.kbs.filter((item) => item.id !== kbId)
  state.members = state.members.filter((item) => item.kbId !== kbId)
  state.documents = state.documents.filter((item) => item.kbId !== kbId)
  return buildResponse(config, 200, ok(null))
}

function listMembers(kbId: number): KbMember[] {
  return state.members.filter((item) => item.kbId === kbId)
}

function addMember(config: InternalAxiosRequestConfig, kbId: number): AxiosResponse {
  const body = readBody<{ subjectType: 'USER' | 'ROLE'; subjectId: number; perm: KbMember['perm'] }>(config)
  if (state.members.some((item) => item.kbId === kbId && item.subjectType === body.subjectType && item.subjectId === body.subjectId)) {
    return fail(config, 30003, '该主体已是知识库成员')
  }
  const member: KbMember = {
    id: nextId(),
    kbId,
    subjectType: body.subjectType,
    subjectId: body.subjectId,
    perm: body.perm,
    createTime: now()
  }
  state.members.push(member)
  return buildResponse(config, 200, ok(member))
}

function updateMember(config: InternalAxiosRequestConfig, memberId: number): AxiosResponse {
  const member = state.members.find((item) => item.id === memberId)
  if (!member) {
    return fail(config, 30003, '成员不存在')
  }
  member.perm = readBody<{ perm: KbMember['perm'] }>(config).perm
  return buildResponse(config, 200, ok(member))
}

// ================================================================ 文档

function pageDocuments(config: InternalAxiosRequestConfig): AxiosResponse {
  const params = (config.params ?? {}) as { kbId?: number; keyword?: string; status?: number; current?: number; size?: number }
  let records = [...state.documents]
  if (params.kbId) {
    records = records.filter((item) => item.kbId === params.kbId)
  }
  if (params.keyword) {
    records = records.filter((item) => item.fileName.includes(params.keyword as string))
  }
  if (params.status !== undefined && params.status !== null) {
    records = records.filter((item) => item.status === params.status)
  }
  const current = params.current ?? 1
  const size = params.size ?? 10
  const start = (current - 1) * size
  return buildResponse(
    config,
    200,
    ok({ records: records.slice(start, start + size), total: records.length, current, size })
  )
}

function uploadDocument(config: InternalAxiosRequestConfig): AxiosResponse {
  const form = config.data as FormData
  const kbId = Number(form.get('kbId'))
  const file = form.get('file') as File | null
  if (!kbId || !file) {
    return fail(config, 10001, '缺少 kbId 或 file')
  }
  const ext = file.name.includes('.') ? file.name.split('.').pop()! : ''
  const document: DocumentItem = {
    id: nextId(),
    kbId,
    fileName: file.name,
    fileExt: ext,
    contentType: file.type || 'application/octet-stream',
    fileSize: file.size,
    fileMd5: `mock-md5-${state.seq}`,
    status: 0,
    statusDesc: '待解析',
    chunkCount: 0,
    uploaderId: MOCK_USER.id,
    createTime: now()
  }
  state.documents.unshift(document)
  const kb = state.kbs.find((item) => item.id === kbId)
  if (kb) {
    kb.docCount += 1
  }
  return buildResponse(config, 200, ok(document))
}

/** 解析状态：触发解析后 2.5 秒内为"解析中"，之后变为"解析成功"（模拟异步进度） */
function parseStatus(config: InternalAxiosRequestConfig, docId: number): AxiosResponse {
  const document = state.documents.find((item) => item.id === docId)
  if (!document) {
    return fail(config, 30003, '文档不存在')
  }
  const startedAt = state.parseStartedAt[docId]
  if (startedAt && document.status === 1) {
    const elapsed = Date.now() - startedAt
    if (elapsed >= 2500) {
      document.status = 2
      document.statusDesc = '解析成功'
      document.chunkCount = 3
      const kb = state.kbs.find((item) => item.id === document.kbId)
      if (kb) {
        kb.chunkCount += 3
      }
    }
  }
  return buildResponse(
    config,
    200,
    ok({
      documentId: document.id,
      kbId: document.kbId,
      fileName: document.fileName,
      status: document.status,
      statusDesc: document.statusDesc,
      chunkCount: document.chunkCount,
      errorMsg: document.errorMsg,
      updateTime: now()
    })
  )
}

function pageChunks(config: InternalAxiosRequestConfig, docId: number): AxiosResponse {
  const document = state.documents.find((item) => item.id === docId)
  const total = document?.chunkCount ?? 0
  const params = (config.params ?? {}) as { current?: number; size?: number }
  const current = params.current ?? 1
  const size = params.size ?? 10
  const records: ChunkItem[] = []
  for (let index = 0; index < total; index += 1) {
    records.push({
      id: docId * 10 + index,
      docId,
      chunkIndex: index,
      content: `（mock 切片 ${index + 1}）这是文档《${document?.fileName ?? ''}》的第 ${index + 1} 段正文示例，用于预览切片列表样式。`,
      contentLength: 60,
      charStart: index * 512,
      charEnd: index * 512 + 512,
      tokenCount: 102,
      vectorStatus: 1,
      createTime: now()
    })
  }
  return buildResponse(config, 200, ok({ records, total, current, size }))
}

// ================================================================ 对话

/** 构造一条 mock 回答：按问题类型决定工具链，形状与后端 ChatAnswer 一致 */
function buildAnswer(query: string, sessionId: string): ChatAnswer {
  // 判定规则刻意与后端 LocalAgentPlanner 对齐：后端统计类只认"统计/文档数/几篇/有多少/
  // 多少篇文档"这类，裸的"多少"不算（"金额是多少"应走向量检索 + 信息抽取）。
  // 两者规则不一致时，mock 预览的工具链会与真实后端不同，等于给出误导性的预览结果。
  const isStatistics =
    /统计|文档(数|数量)|几篇|类型分布|格式分布|总字符|字符总数|一共多少|总共多少|有多少|多少(篇|份|个)?(文档|文件|资料|切片)/.test(
      query
    )
  const isField = /金额|费用|价格|预算|报价|日期|时间|期限|工期|条款|规定|比例|百分比/.test(query)
  const steps: StepTrace[] = []

  if (isStatistics) {
    steps.push({
      round: 1,
      thought: '查询属于统计类诉求，向量检索答不准数量问题，应先调用文档统计工具。',
      toolName: 'document_statistics',
      arguments: { kbId: 1 },
      success: true,
      observation: '知识库 1 共有 2 篇文档、6 个切片。'
    })
  } else {
    steps.push({
      round: 1,
      thought: '查询为单一检索诉求，直接调用向量检索工具查找相关资料。',
      toolName: 'vector_search',
      arguments: { query },
      success: true,
      observation: `检索到 2 条相关切片，最相关的是《员工手册.txt》（相关度 0.4577）`
    })
    if (isField) {
      steps.push({
        round: 2,
        thought: '查询中出现需要精确定位的字段，检索已定位到最相关文档，改用信息抽取工具。',
        toolName: 'text_extraction',
        arguments: { documentId: 2001, target: '金额' },
        success: true,
        observation: '从《员工手册.txt》中抽取到 1 处与「金额」相关的内容：差旅补贴标准为每天 200 元。'
      })
    }
  }

  const citations = isStatistics
    ? []
    : [
        { docName: '员工手册.txt', docId: 2001, kbId: 1, chunkId: 9001, score: 0.4577 },
        { docName: '差旅报销标准.txt', docId: 2002, kbId: 1, chunkId: 9002, score: 0.3121 }
      ]

  const tools = steps.map((step) => step.toolName as string)
  const answer = isStatistics
    ? '【本地模拟模式】知识库 1 共有 2 篇文档、6 个切片。'
    : `【本地模拟模式】以下结论由规则规划器整合工具观测结果生成，未调用大模型。\n问题：${query}\n${steps
        .map((step) => `- [第 ${step.round} 轮] ${step.toolName} → ${step.observation}`)
        .join('\n')}`

  return {
    sessionId,
    messageId: `mock-answer-${Date.now()}`,
    query,
    effectiveQuery: query,
    contextUsed: false,
    contextMessages: 0,
    answer,
    mode: 'local',
    planner: 'local-rule-based',
    rounds: steps.length,
    terminated: true,
    terminationReason: '信息充足，由规划器正常终止',
    citations,
    tools,
    steps,
    elapsedMs: 300 + steps.length * 120,
    createdAt: now()
  }
}

function askMock(config: InternalAxiosRequestConfig): AxiosResponse {
  const body = readBody<{ query: string; sessionId?: string }>(config)
  let sessionId = body.sessionId ?? ''
  if (!sessionId) {
    const session: ChatSession = {
      id: `mock-session-${nextId()}`,
      userId: MOCK_USER.id,
      title: body.query.slice(0, 30),
      mode: 'local',
      lastQuestion: body.query,
      messageCount: 0,
      createdAt: now(),
      updatedAt: now()
    }
    state.sessions.unshift(session)
    state.messages[session.id] = []
    sessionId = session.id
  }
  const answer = buildAnswer(body.query, sessionId)
  const list = state.messages[sessionId] ?? []
  list.push({
    id: `mock-user-${Date.now()}`,
    sessionId,
    role: 'USER',
    content: body.query,
    citations: [],
    tools: [],
    steps: []
  })
  list.push({
    id: answer.messageId,
    sessionId,
    role: 'ASSISTANT',
    content: answer.answer,
    mode: answer.mode,
    citations: answer.citations,
    tools: answer.tools,
    steps: answer.steps,
    rounds: answer.rounds,
    elapsedMs: answer.elapsedMs,
    createdAt: answer.createdAt
  })
  state.messages[sessionId] = list
  const session = state.sessions.find((item) => item.id === sessionId)
  if (session) {
    session.messageCount = list.length
    session.lastQuestion = body.query
    session.updatedAt = now()
  }
  return buildResponse(config, 200, ok(answer))
}

function queryLogs(): QueryLogEntry[] {
  return [
    {
      timestamp: Date.now(),
      userId: MOCK_USER.id,
      username: MOCK_USER.username,
      source: 'chat',
      query: '年假有几天',
      sessionId: 'mock-session-1',
      strategy: 'vector_search',
      hitCount: 1,
      cached: true,
      rateLimited: false,
      rounds: 1,
      elapsedMs: 42,
      success: true
    },
    {
      timestamp: Date.now() - 60000,
      userId: MOCK_USER.id,
      username: MOCK_USER.username,
      source: 'rag',
      query: '差旅报销标准',
      intent: 'SIMPLE_RETRIEVAL',
      strategy: '混合检索（向量 + 关键词加权）',
      hitCount: 2,
      cached: false,
      rateLimited: false,
      rounds: 0,
      elapsedMs: 338,
      success: true
    },
    {
      timestamp: Date.now() - 120000,
      userId: MOCK_USER.id,
      username: MOCK_USER.username,
      source: 'chat',
      query: '连续快速提问示例',
      hitCount: 0,
      cached: false,
      rateLimited: true,
      rounds: 0,
      elapsedMs: 2,
      success: false,
      errorCode: '10006'
    }
  ]
}

function queryLogStats(): QueryLogOverview {
  const logs = queryLogs()
  return {
    total: logs.length,
    bySource: { chat: 2, rag: 1 },
    cachedCount: logs.filter((item) => item.cached).length,
    cacheHitRatio: 0.3333,
    rateLimitedCount: logs.filter((item) => item.rateLimited).length,
    avgElapsedMs: 127.33
  }
}

// ================================================================ 适配器

/** 解析请求路径为片段数组 */
function segmentsOf(config: InternalAxiosRequestConfig): string[] {
  const path = (config.url ?? '').split('?')[0]
  return path.split('/').filter((item) => item.length > 0)
}

/** 按方法 + 路径分发到具体的 mock 处理器 */
function dispatch(config: InternalAxiosRequestConfig): AxiosResponse {
  const method = (config.method ?? 'get').toLowerCase()
  const parts = segmentsOf(config)

  // ---- 基础 ----
  if (parts[0] === 'health' && parts[1] === 'ping') {
    return buildResponse(
      config,
      200,
      ok({
        application: 'enterprise-knowledge-base',
        version: '1.0.0',
        stage: 'mock',
        status: 'UP',
        serverTime: now()
      })
    )
  }
  if (parts[0] === 'auth') {
    if (parts[1] === 'login') {
      return buildResponse(
        config,
        200,
        ok({ token: 'mock-token', tokenType: 'Bearer', expiresIn: 7200, user: MOCK_USER })
      )
    }
    if (parts[1] === 'me') {
      return buildResponse(config, 200, ok(MOCK_USER))
    }
    if (parts[1] === 'logout') {
      return buildResponse(config, 200, ok(null))
    }
  }

  // ---- 知识库与成员 ----
  if (parts[0] === 'knowledge-bases') {
    const kbId = Number(parts[1])
    if (parts.length === 1) {
      if (method === 'get') {
        return buildResponse(config, 200, ok(listKbs()))
      }
      if (method === 'post') {
        return createKb(config)
      }
    }
    if (parts.length === 2) {
      if (method === 'patch' || method === 'put') {
        return updateKb(config, kbId)
      }
      if (method === 'delete') {
        return deleteKb(config, kbId)
      }
    }
    if (parts[2] === 'members') {
      if (parts.length === 3) {
        if (method === 'get') {
          return buildResponse(config, 200, ok(listMembers(kbId)))
        }
        if (method === 'post') {
          return addMember(config, kbId)
        }
      }
      if (parts.length === 4) {
        const memberId = Number(parts[3])
        if (method === 'patch' || method === 'put') {
          return updateMember(config, memberId)
        }
        if (method === 'delete') {
          state.members = state.members.filter((item) => item.id !== memberId)
          return buildResponse(config, 200, ok(null))
        }
      }
    }
  }

  // ---- 文档 ----
  if (parts[0] === 'documents') {
    if (parts.length === 1 && method === 'get') {
      return pageDocuments(config)
    }
    if (parts[1] === 'upload' && parts[2] === 'simple' && method === 'post') {
      return uploadDocument(config)
    }
    const docId = Number(parts[1])
    if (!Number.isNaN(docId)) {
      if (parts.length === 2) {
        if (method === 'get') {
          const document = state.documents.find((item) => item.id === docId)
          return document ? buildResponse(config, 200, ok(document)) : fail(config, 30003, '文档不存在')
        }
        if (method === 'delete') {
          state.documents = state.documents.filter((item) => item.id !== docId)
          return buildResponse(config, 200, ok(null))
        }
      }
      if (parts[2] === 'parse' && method === 'post') {
        const document = state.documents.find((item) => item.id === docId)
        if (document) {
          document.status = 1
          document.statusDesc = '解析中'
          state.parseStartedAt[docId] = Date.now()
        }
        return buildResponse(config, 200, ok(null))
      }
      if (parts[2] === 'parse-status' && method === 'get') {
        return parseStatus(config, docId)
      }
      if (parts[2] === 'chunks' && method === 'get') {
        return pageChunks(config, docId)
      }
      if (parts[2] === 'download-url' && method === 'get') {
        return buildResponse(config, 200, ok('https://example.com/mock-download'))
      }
    }
  }

  // ---- 向量化 ----
  if (parts[0] === 'vector' && parts[1] === 'documents' && parts[3] === 'vectorize' && method === 'post') {
    const docId = Number(parts[2])
    return buildResponse(
      config,
      200,
      ok({
        scope: `document:${docId}`,
        accepted: 3,
        skipped: 0,
        provider: 'hashing',
        dimension: 1024,
        message: '已提交向量化（mock）'
      })
    )
  }

  // ---- 对话 ----
  if (parts[0] === 'chat') {
    if (parts[1] === 'ask' && method === 'post') {
      return askMock(config)
    }
    if (parts[1] === 'query-logs') {
      if (parts[2] === 'overview') {
        return buildResponse(config, 200, ok(queryLogStats()))
      }
      return buildResponse(config, 200, ok(queryLogs()))
    }
    if (parts[1] === 'sessions') {
      if (parts.length === 2) {
        if (method === 'get') {
          return buildResponse(config, 200, ok(state.sessions))
        }
        if (method === 'post') {
          const title = readBody<{ title?: string }>(config).title
          const session: ChatSession = {
            id: `mock-session-${nextId()}`,
            userId: MOCK_USER.id,
            title: title || '新会话',
            mode: 'local',
            messageCount: 0,
            createdAt: now(),
            updatedAt: now()
          }
          state.sessions.unshift(session)
          state.messages[session.id] = []
          return buildResponse(config, 200, ok(session))
        }
      }
      const sessionId = parts[2]
      if (parts.length === 3) {
        if (method === 'get') {
          const session = state.sessions.find((item) => item.id === sessionId)
          return session ? buildResponse(config, 200, ok(session)) : fail(config, 60001, '会话不存在或已过期')
        }
        if (method === 'patch') {
          const session = state.sessions.find((item) => item.id === sessionId)
          if (!session) {
            return fail(config, 60001, '会话不存在或已过期')
          }
          session.title = readBody<{ title: string }>(config).title
          return buildResponse(config, 200, ok(session))
        }
        if (method === 'delete') {
          state.sessions = state.sessions.filter((item) => item.id !== sessionId)
          delete state.messages[sessionId]
          return buildResponse(config, 200, ok(null))
        }
      }
      if (parts[3] === 'messages') {
        if (method === 'get') {
          return buildResponse(config, 200, ok(state.messages[sessionId] ?? []))
        }
        if (method === 'delete') {
          state.messages[sessionId] = []
          const session = state.sessions.find((item) => item.id === sessionId)
          if (session) {
            session.messageCount = 0
          }
          return buildResponse(config, 200, ok(session ?? null))
        }
      }
    }
  }

  // 未覆盖的接口：明确报错，避免"页面空白但没人知道为什么"
  throw new AxiosError(
    `[mock] 未覆盖的接口：${method.toUpperCase()} ${config.url}`,
    'ERR_MOCK_NOT_FOUND',
    config,
    null,
    buildResponse(config, 404, {
      code: 10003,
      message: `mock 未覆盖该接口：${method.toUpperCase()} ${config.url}`,
      data: null
    })
  )
}

/** mock 适配器 */
const mockAdapter: AxiosAdapter = async (config) => {
  await sleep(MOCK_DELAY)
  return dispatch(config as InternalAxiosRequestConfig)
}

/**
 * 安装 mock（在 main.ts 中按环境变量调用）
 */
export function setupMock(): void {
  service.defaults.adapter = mockAdapter
  // eslint-disable-next-line no-console
  console.info('[mock] 前端 mock 已启用：所有请求由内存数据作答，不会发往后端')
}
