import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { fetchCurrentUser, login as loginApi, logout as logoutApi } from '@/api/auth'
import { TOKEN_KEY } from '@/api/request'
import { useChatStore } from '@/stores/chat'
import type { LoginParams, UserInfo } from '@/types/auth'

/**
 * 登录用户状态
 *
 * 令牌持久化在 localStorage（键名与 `api/request.ts` 共用），
 * 刷新页面后路由守卫会用令牌重新拉取用户信息与权限码。
 */
export const useUserStore = defineStore('user', () => {
  const token = ref<string>(localStorage.getItem(TOKEN_KEY) ?? '')
  const userInfo = ref<UserInfo | null>(null)
  /** 是否已加载过用户信息（避免守卫重复请求） */
  const loaded = ref(false)

  const isLoggedIn = computed(() => Boolean(token.value))
  const permissions = computed<string[]>(() => userInfo.value?.permissions ?? [])
  const roles = computed<string[]>(() => userInfo.value?.roles ?? [])
  const displayName = computed(() => userInfo.value?.nickname || userInfo.value?.username || '未登录')

  /**
   * 写入或清除令牌
   *
   * @param value 令牌，空字符串表示清除
   */
  function setToken(value: string): void {
    token.value = value
    if (value) {
      localStorage.setItem(TOKEN_KEY, value)
    } else {
      localStorage.removeItem(TOKEN_KEY)
    }
  }

  /**
   * 是否拥有某个权限码（后端 UserInfoResponse.permissions）
   *
   * @param code 权限码，如 kb:create
   * @returns 是否拥有
   */
  function hasPermission(code: string): boolean {
    return permissions.value.includes(code)
  }

  /**
   * 登录：写入令牌与用户信息
   *
   * 登录前先清空全部账号上下文：既覆盖"登出后换账号"的正常路径，
   * 也防御"未登出直接登录另一个账号"（例如多标签页）导致上一账号状态残留。
   *
   * @param params 用户名与密码
   */
  async function login(params: LoginParams): Promise<void> {
    resetAccountContext()
    const result = await loginApi(params)
    setToken(result.token)
    userInfo.value = result.user
    loaded.value = true
  }

  /**
   * 拉取当前用户信息（刷新页面后由路由守卫调用）
   */
  async function loadCurrentUser(): Promise<void> {
    if (!token.value) {
      return
    }
    userInfo.value = await fetchCurrentUser()
    loaded.value = true
  }

  /**
   * 退出登录：通知后端失效令牌，并清空本地状态
   *
   * 后端会把该账号的令牌代际 +1，本令牌立即失效（不依赖前端是否记得丢弃）。
   */
  async function logout(): Promise<void> {
    try {
      if (token.value) {
        await logoutApi()
      }
    } catch {
      // 退出失败不影响本地清理：服务端已按代际失效，令牌过期时间是最后兜底
    } finally {
      resetAccountContext()
    }
  }

  /** 清空本地登录状态（401 拦截与主动退出共用） */
  function reset(): void {
    setToken('')
    userInfo.value = null
    loaded.value = false
  }

  /**
   * 清空账号相关的全部本地状态（登出、令牌失效、切换账号共用）
   *
   * <p>只重置 user store 是不够的：对话 store 里还留着上一账号的会话列表、消息流、
   * 引用来源与 Agent 轨迹（其中包含该账号可见的知识库等权限上下文），
   * 换账号后这些内容在页面上依然可见 —— 这正是"会话上下文残留泄露"的成因。</p>
   *
   * <p>注：{@code api/request.ts} 的 401 拦截走整页跳转（{@code window.location.assign}），
   * 内存状态随之整体销毁，因此那条路径无需额外清理。</p>
   */
  function resetAccountContext(): void {
    reset()
    useChatStore().reset()
  }

  return {
    token,
    userInfo,
    loaded,
    isLoggedIn,
    permissions,
    roles,
    displayName,
    setToken,
    hasPermission,
    login,
    loadCurrentUser,
    logout,
    reset,
    resetAccountContext
  }
})
