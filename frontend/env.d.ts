/// <reference types="vite/client" />

/** 让 TypeScript 认识 .vue 单文件组件 */
declare module '*.vue' {
  import type { DefineComponent } from 'vue'
  const component: DefineComponent<Record<string, unknown>, Record<string, unknown>, unknown>
  export default component
}

/** 环境变量类型声明，新增 VITE_ 变量时同步补充 */
interface ImportMetaEnv {
  readonly VITE_APP_TITLE: string
  readonly VITE_API_BASE_URL: string
  /** 是否启用前端 mock（'true' 时后端未启动也能预览 UI） */
  readonly VITE_MOCK_ENABLED: string
  /** 429 自动重试的最大等待秒数，超过则不自动重试而是提示用户 */
  readonly VITE_RETRY_MAX_WAIT_SECONDS: string
  /** 429 最多自动重试次数 */
  readonly VITE_RETRY_MAX_ATTEMPTS: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
