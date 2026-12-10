import { defineStore } from 'pinia'
import { ref } from 'vue'
import { fetchHealthRaw, type HealthInfo } from '@/api/health'

/**
 * 全局应用状态
 *
 * 阶段1只维护「后端连通状态」；阶段2起追加当前登录用户、权限码等。
 */
export const useAppStore = defineStore('app', () => {
  /** 后端是否已连通成功 */
  const backendOnline = ref(false)

  /** 后端返回的应用信息 */
  const backendInfo = ref<HealthInfo | null>(null)

  /** 后端响应中的 traceId，便于排查问题 */
  const lastTraceId = ref('')

  /** 最近一次探测时间 */
  const lastCheckTime = ref('')

  /**
   * 调用后端健康检查接口并更新状态
   *
   * @returns 是否连通成功
   */
  async function checkBackend(): Promise<boolean> {
    try {
      const result = await fetchHealthRaw()
      backendOnline.value = result.code === 0
      backendInfo.value = result.data
      lastTraceId.value = result.traceId ?? ''
      lastCheckTime.value = new Date().toLocaleString('zh-CN')
      return backendOnline.value
    } catch {
      backendOnline.value = false
      backendInfo.value = null
      lastTraceId.value = ''
      lastCheckTime.value = new Date().toLocaleString('zh-CN')
      return false
    }
  }

  return { backendOnline, backendInfo, lastTraceId, lastCheckTime, checkBackend }
})
