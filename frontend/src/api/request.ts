import axios, { AxiosError, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios'
import { ElMessage } from 'element-plus'

/**
 * 统一请求层
 *
 * 三件事：① 附加令牌；② 解包后端的统一响应体；③ 统一错误提示与限流退避。
 *
 * 后端约定（见 README「核心约定」）：
 *   - 响应体固定 `{code,message,data,traceId,timestamp}`，`code === 0` 为成功；
 *   - HTTP 状态码一律 200，**唯一例外是限流返回 429**（带 `Retry-After`）。
 * 因此这里必须同时处理"业务失败（HTTP 200 + code !== 0）"与"传输失败（非 2xx）"两条路径。
 */

/** 后端统一响应体，与 `com.enterprise.kb.common.api.Result` 一一对应 */
export interface ApiResult<T = unknown> {
  code: number
  message: string
  data: T
  traceId?: string
  timestamp?: number
}

/** 业务成功码，与后端 ResultCode.SUCCESS 保持一致 */
export const SUCCESS_CODE = 0

/** 限流错误码，与后端 ResultCode.RATE_LIMIT_EXCEEDED 一致 */
export const RATE_LIMIT_CODE = 10006

/** 会话不存在（后端 60001），页面可据此回到"新会话" */
export const SESSION_NOT_FOUND_CODE = 60001

/**
 * 业务异常：携带后端 code 与 traceId。
 *
 * 页面用 `err instanceof BizError && err.code === xxx` 做分支处理，
 * 而不是去解析错误文案——文案会改，错误码是契约。
 */
export class BizError extends Error {
  readonly code: number
  readonly traceId?: string

  constructor(code: number, message: string, traceId?: string) {
    super(message)
    this.name = 'BizError'
    this.code = code
    this.traceId = traceId
  }
}

/** 请求级扩展配置 */
export interface RequestOptions {
  /** 跳过全局错误弹窗（轮询类请求用，避免刷屏） */
  silent?: boolean
  /** 是否对 429 做自动退避重试，默认开启 */
  retry429?: boolean
  /** 自动重试的最大等待秒数（超过则只提示不重试） */
  retryMaxWaitSeconds?: number
  /** 最多自动重试次数 */
  retryMaxAttempts?: number
  /** 已重试次数（内部使用，勿手工设置） */
  retryCount?: number
}

/** 把扩展配置合并进 axios 的请求配置类型，业务代码即可直接写 { silent: true } */
declare module 'axios' {
  // eslint-disable-next-line @typescript-eslint/no-empty-interface
  export interface AxiosRequestConfig extends RequestOptions {}
}

/** 环境变量解析（.env.development） */
const MOCK_ENABLED = import.meta.env.VITE_MOCK_ENABLED === 'true'
const DEFAULT_MAX_WAIT_SECONDS = Number(import.meta.env.VITE_RETRY_MAX_WAIT_SECONDS ?? 5)
const DEFAULT_MAX_ATTEMPTS = Number(import.meta.env.VITE_RETRY_MAX_ATTEMPTS ?? 1)

/** 令牌在 localStorage 中的键名（与 stores/user.ts 共用） */
export const TOKEN_KEY = 'kb_token'

/** axios 实例：baseURL 取环境变量（开发环境为 /api，由 Vite 代理到后端） */
/**
 * 大整数安全的 JSON 解析（修复：雪花ID 在浏览器里丢精度）。
 *
 * <p>后端主键是 19 位雪花ID（如 `2102625088247123970`），超过 JS 的
 * `Number.MAX_SAFE_INTEGER`（9007199254740991）。axios 默认用 `JSON.parse` 解析响应，
 * 精度在解析瞬间就丢了：`2102625088247123970` → `2102625088247124000`。
 * 前端再把这个数传回后端，就变成"另一个不存在的ID"——实测症状是
 * <b>新建知识库打开成员弹窗请求 `/{已被抹掉的ID}/members`，后端返回 30001「知识库不存在」</b>
 * （接口与SQL本身都正确，问题全在浏览器这一侧）。</p>
 *
 * <p>处理方式：解析前扫描一遍原文，把<b>字符串外部</b>且超出安全整数范围的数字字面量
 * 改写成字符串，其余原样解析。这样 ID 全程以字符串透传，后端接口契约、表结构、
 * 权限逻辑都不需要动。</p>
 *
 * <p>为什么不用正则一把梭：正则无法区分"JSON 数字"与"字符串里的长数字"
 * （正文、备注、错误信息里都可能出现 16 位以上的数字），一旦误改会直接把 JSON 弄坏，
 * 于是这里做了一个最小的字符串感知扫描。</p>
 *
 * @param text 响应原文
 * @returns 解析结果
 */
export function parsePreservingBigIntegers(text: string): unknown {
  let output = ''
  let inString = false
  let escaped = false
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i]
    if (inString) {
      output += ch
      if (escaped) {
        escaped = false
      } else if (ch === '\\') {
        escaped = true
      } else if (ch === '"') {
        inString = false
      }
      continue
    }
    if (ch === '"') {
      inString = true
      output += ch
      continue
    }
    // 只有字符串外部才可能是 JSON 数字字面量
    if (ch === '-' || (ch >= '0' && ch <= '9')) {
      let end = i
      while (end < text.length && /[-+0-9.eE]/.test(text[end])) {
        end += 1
      }
      const literal = text.slice(i, end)
      const isInteger = !/[.eE]/.test(literal)
      const unsafe = isInteger && !Number.isSafeInteger(Number(literal))
      output += unsafe ? `"${literal}"` : literal
      i = end - 1
      continue
    }
    output += ch
  }
  return JSON.parse(output)
}

const service = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '/api',
  timeout: 30000,
  headers: { 'Content-Type': 'application/json;charset=UTF-8' },
  // 覆盖 axios 默认的 transformResponse：先做大整数保护再解析，
  // 否则 19 位雪花ID在 JSON.parse 阶段就会丢精度（详见 parsePreservingBigIntegers）
  transformResponse: [
    (data: unknown) => {
      if (typeof data !== 'string') {
        return data
      }
      const text = data.trim()
      if (!text.startsWith('{') && !text.startsWith('[')) {
        return data
      }
      try {
        return parsePreservingBigIntegers(data)
      } catch {
        // 解析失败时退回原文，由原有错误处理链路给出提示，不改变既有行为
        return data
      }
    }
  ]
})

// ---------------------------------------------------------------- 请求拦截

service.interceptors.request.use(
  (config: InternalAxiosRequestConfig) => {
    const token = localStorage.getItem(TOKEN_KEY)
    if (token) {
      config.headers.Authorization = `Bearer ${token}`
    }
    return config
  },
  (error: unknown) => Promise.reject(error)
)

// ---------------------------------------------------------------- 提示去重

/** 相同文案在短时间内只弹一次：并发请求同时失败时不至于刷屏 */
const recentToasts = new Map<string, number>()
const TOAST_INTERVAL = 1500

function toastError(message: string): void {
  const now = Date.now()
  const last = recentToasts.get(message) ?? 0
  if (now - last < TOAST_INTERVAL) {
    return
  }
  recentToasts.set(message, now)
  ElMessage.error(message)
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

// ---------------------------------------------------------------- 响应拦截

/**
 * 解析 Retry-After 响应头（单位：秒）
 *
 * @param error 传输错误
 * @returns 建议等待秒数，取不到时回退为 1 秒
 */
function parseRetryAfter(error: AxiosError<ApiResult>): number {
  const raw = error.response?.headers?.['retry-after']
  const parsed = Number.parseInt(String(raw ?? ''), 10)
  return Number.isFinite(parsed) && parsed > 0 ? parsed : 1
}

/**
 * 处理 429：在等待时间可接受时自动退避重试，否则提示用户稍后手动重试
 *
 * 为什么不无条件重试：Retry-After 可能是 58 秒，页面静默等 58 秒会被当成卡死。
 * 因此只对"短等待"自动重试，长等待明确告知剩余时间。
 *
 * @param error 传输错误
 * @returns 重试结果或拒绝
 */
async function handleRateLimited(error: AxiosError<ApiResult>): Promise<unknown> {
  const config = error.config as (InternalAxiosRequestConfig & RequestOptions) | undefined
  const message = error.response?.data?.message ?? '请求过于频繁，请稍后重试'

  if (!config || config.retry429 === false) {
    toastError(message)
    return Promise.reject(new BizError(RATE_LIMIT_CODE, message, error.response?.data?.traceId))
  }

  const waitSeconds = parseRetryAfter(error)
  const maxWait = config.retryMaxWaitSeconds ?? DEFAULT_MAX_WAIT_SECONDS
  const maxAttempts = config.retryMaxAttempts ?? DEFAULT_MAX_ATTEMPTS
  const used = config.retryCount ?? 0

  if (used >= maxAttempts || waitSeconds > maxWait) {
    const tip = `${message}（${waitSeconds} 秒后可重试）`
    if (!config.silent) {
      ElMessage.warning(tip)
    }
    return Promise.reject(new BizError(RATE_LIMIT_CODE, tip, error.response?.data?.traceId))
  }

  config.retryCount = used + 1
  if (!config.silent) {
    ElMessage.warning(`${message}，${waitSeconds} 秒后自动重试（第 ${config.retryCount} 次）`)
  }
  await sleep(waitSeconds * 1000)
  return service(config)
}

/**
 * 处理 401：清令牌并回到登录页（带 redirect，登录后跳回原页面）
 *
 * 刻意不 import 路由实例：`request → router → store → api` 会形成模块循环
 * （Rollup 也会为此报"动态导入不会分包"的警告）。令牌失效本就该丢弃全部内存状态，
 * 整页跳转既避开了循环，也顺带把可能残留的脏状态一并清掉。
 */
function handleUnauthorized(): void {
  localStorage.removeItem(TOKEN_KEY)
  const { pathname, search, hash } = window.location
  if (pathname === '/login') {
    return
  }
  ElMessage.warning('登录已过期，请重新登录')
  const redirect = encodeURIComponent(`${pathname}${search}${hash}`)
  window.location.assign(`/login?redirect=${redirect}`)
}

service.interceptors.response.use(
  (response: AxiosResponse<ApiResult>) => {
    const result = response.data
    // 非统一响应体（如静态资源）直接放行
    if (!result || typeof result.code !== 'number') {
      return response
    }
    if (result.code !== SUCCESS_CODE) {
      const options = response.config as RequestOptions
      if (!options.silent) {
        toastError(result.message || '请求失败')
      }
      return Promise.reject(new BizError(result.code, result.message || '请求失败', result.traceId))
    }
    return response
  },
  async (error: AxiosError<ApiResult>) => {
    const status = error.response?.status
    const options = (error.config as RequestOptions | undefined) ?? {}

    if (status === 429) {
      return handleRateLimited(error)
    }
    if (status === 401) {
      handleUnauthorized()
      return Promise.reject(new BizError(20001, '登录已过期，请重新登录'))
    }

    let message = '网络异常，请检查后端服务是否已启动'
    if (status === 403) {
      message = '无权访问该资源'
    } else if (status && status >= 500) {
      message = '服务端异常，请稍后重试'
    } else if (error.response?.data?.message) {
      message = error.response.data.message
    } else if (error.code === 'ECONNABORTED') {
      message = '请求超时，请稍后重试'
    }
    if (!options.silent) {
      toastError(message)
    }
    return Promise.reject(new BizError(status ?? 0, message, error.response?.data?.traceId))
  }
)

// ---------------------------------------------------------------- 快捷方法

/**
 * GET 请求，直接返回业务数据 data
 *
 * @param url     接口路径，不含 /api 前缀
 * @param params  查询参数
 * @param options 请求级选项
 * @returns 业务数据
 */
export async function get<T>(
  url: string,
  params?: Record<string, unknown>,
  options?: RequestOptions
): Promise<T> {
  const response = await service.get<ApiResult<T>>(url, { params, ...options })
  return response.data.data
}

/**
 * GET 请求，返回完整统一响应体（需要展示 code / traceId 时用）
 *
 * @param url    接口路径
 * @param params 查询参数
 * @returns 完整响应体
 */
export async function getRaw<T>(url: string, params?: Record<string, unknown>): Promise<ApiResult<T>> {
  const response = await service.get<ApiResult<T>>(url, { params })
  return response.data
}

/**
 * POST 请求，直接返回业务数据 data
 *
 * @param url     接口路径
 * @param data    请求体
 * @param options 请求级选项
 * @returns 业务数据
 */
export async function post<T>(url: string, data?: unknown, options?: RequestOptions): Promise<T> {
  const response = await service.post<ApiResult<T>>(url, data, options)
  return response.data.data
}

/**
 * PUT 请求，直接返回业务数据 data
 *
 * @param url     接口路径
 * @param data    请求体
 * @param options 请求级选项
 * @returns 业务数据
 */
export async function put<T>(url: string, data?: unknown, options?: RequestOptions): Promise<T> {
  const response = await service.put<ApiResult<T>>(url, data, options)
  return response.data.data
}

/**
 * PATCH 请求，直接返回业务数据 data
 *
 * @param url     接口路径
 * @param data    请求体
 * @param options 请求级选项
 * @returns 业务数据
 */
export async function patch<T>(url: string, data?: unknown, options?: RequestOptions): Promise<T> {
  const response = await service.patch<ApiResult<T>>(url, data, options)
  return response.data.data
}

/**
 * DELETE 请求，直接返回业务数据 data
 *
 * @param url     接口路径
 * @param options 请求级选项
 * @returns 业务数据
 */
export async function del<T = void>(url: string, options?: RequestOptions): Promise<T> {
  const response = await service.delete<ApiResult<T>>(url, options)
  return response.data.data
}

/**
 * DELETE 请求（带 JSON 请求体），直接返回业务数据 data
 *
 * <p>通用 {@link del} 只能传 query 参数；批量删除类接口（如 P3-08 检索历史
 * `DELETE /api/rag/history/batch`）按接口契约需要 `{ ids: [...] }` 请求体，
 * axios 的 `delete` 支持 `config.data`，这里单独暴露一个入口。</p>
 *
 * @param url     接口路径
 * @param data    请求体
 * @param options 请求级选项
 * @returns 业务数据
 */
export async function delWithBody<T = void>(
  url: string,
  data?: unknown,
  options?: RequestOptions
): Promise<T> {
  const response = await service.delete<ApiResult<T>>(url, { data, ...options })
  return response.data.data
}

/**
 * GET 请求（二进制流）：用于"后端代理下载"这类返回文件流的接口。
 *
 * 与 {@link get} 的区别：不做统一响应体的 `data` 解包——`responseType: 'blob'` 拿到的就是文件流本身。
 * 本项目 HTTP 一律 200（含业务错误），因此当后端把错误也以统一响应体返回时，
 * 这里拿到的会是一个 JSON Blob，由调用方识别后转成 {@link BizError}。
 *
 * @param url     接口路径
 * @param params  查询参数
 * @param options 请求级选项
 * @returns 文件流与建议文件名（取自 Content-Disposition）
 */
export async function getBlob(
  url: string,
  params?: Record<string, unknown>,
  options?: RequestOptions
): Promise<{ blob: Blob; fileName?: string }> {
  const response = await service.get<Blob>(url, { params, responseType: 'blob', ...options })
  return {
    blob: response.data,
    fileName: parseContentDispositionFileName(response.headers?.['content-disposition'])
  }
}

/**
 * 从 Content-Disposition 解析文件名（兼容 RFC 5987 的 filename*）
 *
 * @param disposition 响应头
 * @returns 文件名；解析不到时返回 undefined
 */
function parseContentDispositionFileName(disposition?: unknown): string | undefined {
  const value = typeof disposition === 'string' ? disposition : ''
  if (!value) {
    return undefined
  }
  const utf8 = /filename\*=UTF-8''([^;]+)/i.exec(value)
  if (utf8) {
    try {
      return decodeURIComponent(utf8[1])
    } catch {
      return utf8[1]
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(value)
  return plain ? plain[1] : undefined
}

/**
 * 上传文件（multipart/form-data）
 *
 * 不手工设置 boundary：axios 在浏览器环境会清掉该头，由浏览器补上正确的 boundary。
 *
 * @param url        接口路径
 * @param formData   表单数据
 * @param onProgress 上传进度回调（0-100）
 * @param options    请求级选项
 * @returns 业务数据
 */
export async function upload<T>(
  url: string,
  formData: FormData,
  onProgress?: (percent: number) => void,
  options?: RequestOptions
): Promise<T> {
  const response = await service.post<ApiResult<T>>(url, formData, {
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 120000,
    onUploadProgress: (event) => {
      if (!onProgress || !event.total) {
        return
      }
      onProgress(Math.min(100, Math.round((event.loaded * 100) / event.total)))
    },
    ...options
  })
  return response.data.data
}

/** 是否处于 mock 模式（页面可据此显示提示条） */
export const isMockEnabled = MOCK_ENABLED

export default service
