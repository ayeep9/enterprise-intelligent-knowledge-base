/**
 * 【P2-06】排他锁并发压测脚本（本地环境专用）—— 修复版
 *
 * 覆盖三类场景（对应 docs/p2/p2-06-exclusive-lock-stress-test.md）：
 *   SC1 同一文档并发删除        —— 同一 docId 上 N 个并发 DELETE，验证行锁隔离与重复删除
 *   SC2 同一知识库并发上传同名  —— 验证 kb_document 插入 + kb_knowledge_base.doc_count 热点行争抢
 *   SC3 混合：并发上传 + 并发删除不同文档 —— 构造相反加锁顺序，压 AB-BA 死锁与锁等待堆积
 *
 * 本次修复要点（对应 P2-06 复审意见）：
 *   1) 支持 KB_STRESS_KB_ID 指定知识库（默认 1 = 种子知识库），不再依赖解析"创建知识库"响应；
 *   2) 上传后强校验返回的文档ID，缺失/为空立即终止并打印完整响应报文（避免"空 ID"污染后续场景）；
 *   3) 修正 ID 传递链路：先拿到 docId，再用该 docId 执行并发删除；
 *   4) 行锁指标改由外部（PowerShell 执行 SHOW GLOBAL STATUS）通过环境变量注入，
 *      采集缺失只告警不中断压测；死锁痕迹从后端日志统计。
 *
 * 指标口径：
 *   * 吞吐量 / 事务失败率 / P50·P95·P99·最大耗时 —— 请求侧
 *   * 行锁等待（Innodb_row_lock_waits / _time / _time_avg / _time_max）—— MySQL 状态计数器增量（外部注入）
 *   * 死锁发生次数 —— 后端日志中 1213/Deadlock/死锁 行数增量（与 DeadlockRetryExecutor 埋点一致）
 *   * HTTP 请求、HikariCP、JVM —— GET /actuator/prometheus（P2-02 已接入）
 *
 * 安全：仅允许 127.0.0.1 / localhost；结束时通过接口删除本次压测创建的文档（触发向量清理），
 *       并把 docId 列表写进报告，供外部脚本物理清理，确保不污染库。
 *
 * 用法：
 *   node scripts/stress/p2-06-lock-stress.mjs all 16 3
 *   node scripts/stress/p2-06-lock-stress.mjs sc2 32 3 1      # 第 4 个参数为知识库ID
 */
import { readFileSync, writeFileSync } from 'node:fs'

const BASE = process.env.KB_STRESS_BASE_URL || 'http://127.0.0.1:8080'
const ADMIN = process.env.KB_STRESS_ADMIN || 'admin'
const PASSWORD = process.env.KB_STRESS_PASSWORD || '123456'
const METRICS_URL = process.env.KB_STRESS_METRICS || `${BASE}/actuator/prometheus`
const APP_LOG = process.env.KB_STRESS_APP_LOG || ''

const [scenarioArg = 'all', concurrencyArg = '16', roundsArg = '3', kbIdArg = ''] = process.argv.slice(2)
const CONCURRENCY = Math.max(1, Number(concurrencyArg) || 16)
const ROUNDS = Math.max(1, Number(roundsArg) || 3)
const KB_ID = String(process.env.KB_STRESS_KB_ID || kbIdArg || '1')
const SCENARIOS = scenarioArg === 'all' ? ['sc1', 'sc2', 'sc3'] : [scenarioArg]

/** 安全闸门：只允许压测本机 */
const host = new URL(BASE).hostname
if (!['127.0.0.1', 'localhost', '::1'].includes(host)) {
  console.error(`[拒绝执行] 压测脚本仅允许指向本机（当前 host=${host}）`)
  process.exit(2)
}
if (!/^\d+$/.test(KB_ID)) {
  console.error(`[终止] KB_STRESS_KB_ID 必须是数字（当前=${KB_ID}）`)
  process.exit(2)
}

let TOKEN = ''
const createdDocIds = []

// ------------------------------------------------------------------
// 工具
// ------------------------------------------------------------------

const parseJsonEnv = (name) => {
  const raw = process.env[name]
  if (!raw) return null
  try {
    return JSON.parse(raw)
  } catch {
    console.warn(`[告警] 环境变量 ${name} 不是合法 JSON，忽略该指标`)
    return null
  }
}

/** 后端日志中的死锁痕迹计数（累计值，取差值即为本次压测增量） */
const logDeadlockHits = () => {
  if (!APP_LOG) return -1
  try {
    const text = readFileSync(APP_LOG, 'utf8')
    return (text.match(/1213|Deadlock found|死锁/g) || []).length
  } catch {
    return -1
  }
}

const prometheusSnapshot = async () => {
  try {
    const text = await (await fetch(METRICS_URL)).text()
    const pick = (name) => [...text.matchAll(new RegExp(`^${name}(\\{[^}]*\\})?\\s+([\\d.eE+]+)$`, 'gm'))]
      .reduce((sum, m) => sum + Number(m[2]), 0)
    return {
      httpServerRequests: pick('http_server_requests_seconds_count'),
      hikariPending: pick('hikaricp_connections_pending'),
      hikariActive: pick('hikaricp_connections_active'),
      hikariTimeout: pick('hikaricp_connections_timeout_total'),
      jvmThreads: pick('jvm_threads_live_threads')
    }
  } catch (error) {
    return { error: String(error.message || error) }
  }
}

const codeOf = (text) => {
  const m = /"code":(-?\d+)/.exec(text)
  return m ? Number(m[1]) : NaN
}

const login = async () => {
  const res = await fetch(`${BASE}/api/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: ADMIN, password: PASSWORD })
  })
  const text = await res.text()
  const token = JSON.parse(text)?.data?.token
  if (!token) throw new Error('登录失败：' + text.slice(0, 300))
  return token
}

/** 上传文档；文档ID缺失即终止压测并打印完整响应（修复要点 2、3） */
const upload = async (fileName, content) => {
  const form = new FormData()
  form.append('kbId', KB_ID)
  form.append('file', new Blob([content], { type: 'text/plain' }), fileName)
  const started = performance.now()
  const res = await fetch(`${BASE}/api/documents/upload/simple`, {
    method: 'POST', headers: { Authorization: `Bearer ${TOKEN}` }, body: form
  })
  const text = await res.text()
  const cost = performance.now() - started

  let parsed
  try {
    parsed = JSON.parse(text)
  } catch {
    throw new Error(`[终止] 上传响应无法解析为 JSON（HTTP ${res.status}）：\n${text}`)
  }
  const docId = typeof parsed.data === 'object' && parsed.data !== null ? parsed.data.id : parsed.data
  if (parsed.code !== 0 || docId === undefined || docId === null || String(docId).trim() === '') {
    throw new Error(`[终止] 上传未返回有效文档ID（HTTP ${res.status}，code=${parsed.code}）：\n${text}`)
  }
  createdDocIds.push(String(docId))
  return { code: parsed.code, id: String(docId), cost, httpStatus: res.status }
}

const deleteDocument = async (docId) => {
  const started = performance.now()
  const res = await fetch(`${BASE}/api/documents/${docId}`, {
    method: 'DELETE', headers: { Authorization: `Bearer ${TOKEN}` }
  })
  const text = await res.text()
  return { code: codeOf(text), cost: performance.now() - started, httpStatus: res.status }
}

const runConcurrently = async (size, task) => {
  const started = performance.now()
  const settled = await Promise.allSettled(Array.from({ length: size }, (_, index) => task(index)))
  const wall = performance.now() - started
  return {
    wall,
    results: settled.map((r) => (r.status === 'fulfilled' ? r.value : { code: NaN, cost: 0, error: String(r.reason) }))
  }
}

const summarize = (results, wall) => {
  const costs = results.map((r) => r.cost || 0).sort((a, b) => a - b)
  const pick = (p) => (costs.length ? costs[Math.min(costs.length - 1, Math.floor(costs.length * p))] : 0)
  const codes = {}
  for (const r of results) codes[String(r.code)] = (codes[String(r.code)] || 0) + 1
  // 0=成功；30003=文档已不存在（重复删除的预期结果）；其余视为失败
  const failed = results.filter((r) => !(r.code === 0 || r.code === 30003)).length
  return {
    requests: results.length,
    wallMs: Math.round(wall),
    qps: Number((results.length / (wall / 1000)).toFixed(1)),
    p50: Math.round(pick(0.5)), p95: Math.round(pick(0.95)),
    p99: Math.round(pick(0.99)), max: Math.round(costs[costs.length - 1] || 0),
    codes, failures: failed,
    failureRate: results.length ? Number(((failed / results.length) * 100).toFixed(2)) : 0
  }
}

const lockDelta = (before, after) => {
  if (!before || !after) return null
  const delta = {}
  for (const key of new Set([...Object.keys(before), ...Object.keys(after)])) {
    delta[key] = (after[key] || 0) - (before[key] || 0)
  }
  return delta
}

// ------------------------------------------------------------------
// 场景（默认压测知识库 = KB_ID，即种子知识库）
// ------------------------------------------------------------------

const tag = Date.now()

/** SC1：同一文档并发删除 */
const runSc1 = async (round) => {
  const doc = await upload(`STRESS-P2-06-SC1-${tag}-r${round}.txt`, `SC1 round ${round} 内容 ${tag}`)
  const { results, wall } = await runConcurrently(CONCURRENCY, () => deleteDocument(doc.id))
  return { docId: doc.id, ...summarize(results, wall) }
}

/** SC2：同一知识库并发上传同名文档（内容各异 → md5 各异，走插入路径） */
const runSc2 = async (round) => {
  const { results, wall } = await runConcurrently(CONCURRENCY, (index) =>
    upload(`same-name.txt`, `SC2 round ${round} 并发内容 ${index} ${tag}`))
  return { docId: results[0]?.id, ...summarize(results, wall) }
}

/** SC3：混合场景（上传新文档 + 删除不同文档） */
const runSc3 = async (round) => {
  const half = Math.max(1, Math.floor(CONCURRENCY / 2))
  const prepared = []
  for (let i = 0; i < half; i++) {
    prepared.push((await upload(`STRESS-P2-06-SC3-${tag}-r${round}-pre${i}.txt`, `SC3 预备 ${i} ${tag}`)).id)
  }
  const { results, wall } = await runConcurrently(CONCURRENCY, (index) =>
    index % 2 === 0
      ? upload(`STRESS-P2-06-SC3-${tag}-r${round}-new${index}.txt`, `SC3 新增 ${index} ${tag}`)
      : deleteDocument(prepared[index % prepared.length]))
  return { preparedDocs: prepared.length, ...summarize(results, wall) }
}

// ------------------------------------------------------------------
// 主流程
// ------------------------------------------------------------------

/** 通过接口删除本次压测创建的文档（触发向量清理），避免留下脏数据 */
const apiCleanup = async () => {
  let deleted = 0
  let failed = 0
  for (const docId of [...new Set(createdDocIds)]) {
    try {
      const result = await deleteDocument(docId)
      if (result.code === 0 || result.code === 30003) deleted += 1
      else failed += 1
    } catch {
      failed += 1
    }
  }
  return { requested: new Set(createdDocIds).size, deleted, failed }
}

const main = async () => {
  console.log(`【P2-06】排他锁压测 | base=${BASE} | 知识库=${KB_ID} | 场景=${SCENARIOS.join(',')} | 并发=${CONCURRENCY} | 轮次=${ROUNDS}`)
  TOKEN = await login()

  const lockBefore = parseJsonEnv('KB_STRESS_LOCK_BEFORE')
  const lockAfter = parseJsonEnv('KB_STRESS_LOCK_AFTER')
  if (!lockBefore || !lockAfter) {
    console.warn('[告警] 未提供 KB_STRESS_LOCK_BEFORE/AFTER，行锁指标将缺省（不中断压测）')
  }
  const logHitsBefore = logDeadlockHits()
  const report = { base: BASE, kbId: KB_ID, concurrency: CONCURRENCY, rounds: ROUNDS, scenarios: {} }

  for (const scenario of SCENARIOS) {
    const runner = scenario === 'sc1' ? runSc1 : scenario === 'sc2' ? runSc2 : runSc3
    const rounds = []
    for (let round = 1; round <= ROUNDS; round++) {
      const promBefore = await prometheusSnapshot()
      const result = await runner(round)
      const promAfter = await prometheusSnapshot()
      const metricDelta = {}
      for (const key of Object.keys(promBefore)) {
        if (typeof promBefore[key] === 'number' && typeof promAfter[key] === 'number') {
          metricDelta[key] = Number((promAfter[key] - promBefore[key]).toFixed(3))
        }
      }
      rounds.push({ round, result, metricDelta })
      console.log(`  [${scenario.toUpperCase()} r${round}] 请求=${result.requests} QPS=${result.qps} ` +
        `P50=${result.p50}ms P95=${result.p95}ms P99=${result.p99}ms 最大=${result.max}ms ` +
        `失败率=${result.failureRate}% 业务码=${JSON.stringify(result.codes)} ` +
        `Hikari等待=${metricDelta.hikariPending ?? '-'}`)
    }
    report.scenarios[scenario] = rounds
  }

  report.appLog = { before: logHitsBefore, after: logDeadlockHits() }
  report.lockMetrics = { before: lockBefore, after: lockAfter, delta: lockDelta(lockBefore, lockAfter) }
  report.cleanup = await apiCleanup()
  report.createdDocIds = [...new Set(createdDocIds)]

  const outFile = process.env.KB_STRESS_REPORT || 'p2-06-stress-report.json'
  writeFileSync(outFile, JSON.stringify(report, null, 2), 'utf8')
  console.log(`\n接口清理：请求 ${report.cleanup.requested} 篇，成功 ${report.cleanup.deleted} 篇，失败 ${report.cleanup.failed} 篇`)
  if (report.lockMetrics.delta) {
    console.log(`行锁指标增量：${JSON.stringify(report.lockMetrics.delta)}`)
  }
  if (report.appLog.before >= 0) {
    console.log(`后端日志死锁痕迹：${report.appLog.before} → ${report.appLog.after}（增量 ${report.appLog.after - report.appLog.before}）`)
  }
  console.log(`报告已写入 ${outFile}`)
}

main().catch((error) => {
  console.error('压测执行失败：', error.message || error)
  process.exit(1)
})
