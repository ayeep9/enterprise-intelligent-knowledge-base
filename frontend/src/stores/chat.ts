import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import {
  ask as askApi,
  clearSessionMessages,
  createSession,
  deleteSession,
  listMessages,
  listSessions,
  renameSession
} from '@/api/chat'
import { BizError, RATE_LIMIT_CODE, SESSION_NOT_FOUND_CODE } from '@/api/request'
import type { ChatAskParams, ChatMessage, ChatSession } from '@/types/chat'

/**
 * 对话状态
 *
 * 维护会话列表、当前会话与消息流。消息流由两部分拼接：
 *   ① 历史消息（从后端读取，带引用与 Agent 轨迹）；
 *   ② 本轮刚发出的消息（本地立即插入，给出即时反馈，回答回来后替换为完整消息）。
 */
export const useChatStore = defineStore('chat', () => {
  const sessions = ref<ChatSession[]>([])
  const currentSessionId = ref<string>('')
  const messages = ref<ChatMessage[]>([])
  const loadingSessions = ref(false)
  const loadingMessages = ref(false)
  const asking = ref(false)
  /** 最近一次限流的提示（10006），页面据此显示"被限流"提示条 */
  const rateLimitTip = ref('')

  const currentSession = computed(
    () => sessions.value.find((item) => item.id === currentSessionId.value) ?? null
  )

  /** 本地自增ID，仅用于列表渲染的 key，不参与后端交互 */
  let localSeq = 0
  function nextLocalId(prefix: string): string {
    localSeq += 1
    return `${prefix}-${Date.now()}-${localSeq}`
  }

  /** 加载会话列表 */
  async function loadSessions(): Promise<void> {
    loadingSessions.value = true
    try {
      sessions.value = await listSessions()
    } finally {
      loadingSessions.value = false
    }
  }

  /**
   * 切换到指定会话并加载历史消息
   *
   * @param sessionId 会话ID
   */
  async function selectSession(sessionId: string): Promise<void> {
    currentSessionId.value = sessionId
    rateLimitTip.value = ''
    if (!sessionId) {
      messages.value = []
      return
    }
    loadingMessages.value = true
    try {
      messages.value = await listMessages(sessionId, 100)
    } finally {
      loadingMessages.value = false
    }
  }

  /** 开一个新会话（不立即请求后端：后端在首次提问时自动建会话） */
  function startNewSession(): void {
    currentSessionId.value = ''
    messages.value = []
    rateLimitTip.value = ''
  }

  /**
   * 提问
   *
   * @param query 问题
   * @param kbIds 限定知识库（可空）
   * @returns 是否成功
   */
  async function send(query: string, kbIds?: number[], topK?: number): Promise<boolean> {
    const text = query.trim()
    if (!text || asking.value) {
      return false
    }
    rateLimitTip.value = ''
    asking.value = true
    // 用户消息先落本地：即使请求失败，用户也能看到自己问了什么
    messages.value.push({
      id: nextLocalId('local-user'),
      sessionId: currentSessionId.value,
      role: 'USER',
      content: text,
      citations: [],
      tools: [],
      steps: []
    })

    const params: ChatAskParams = { query: text }
    if (currentSessionId.value) {
      params.sessionId = currentSessionId.value
    }
    if (kbIds && kbIds.length > 0) {
      params.kbIds = kbIds
    }
    if (topK) {
      params.topK = topK
    }

    try {
      const answer = await askApi(params)
      currentSessionId.value = answer.sessionId
      messages.value.push({
        id: answer.messageId,
        sessionId: answer.sessionId,
        role: 'ASSISTANT',
        content: answer.answer,
        mode: answer.mode,
        citations: answer.citations ?? [],
        tools: answer.tools ?? [],
        steps: answer.steps ?? [],
        rounds: answer.rounds,
        elapsedMs: answer.elapsedMs,
        historyId: answer.historyId ?? null,
        createdAt: answer.createdAt
      })
      await loadSessions()
      return true
    } catch (error) {
      if (error instanceof BizError && error.code === RATE_LIMIT_CODE) {
        // 限流：在对话流里留一条可见提示，而不是只弹一次 toast
        rateLimitTip.value = error.message
        messages.value.push({
          id: nextLocalId('local-limit'),
          sessionId: currentSessionId.value,
          role: 'ASSISTANT',
          content: `请求被限流：${error.message}`,
          citations: [],
          tools: [],
          steps: [],
          errorCode: String(error.code)
        })
        return false
      }
      if (error instanceof BizError && error.code === SESSION_NOT_FOUND_CODE) {
        // 会话已过期/被删除：清掉本地会话，下一次提问会自动新建
        currentSessionId.value = ''
      }
      const message = error instanceof Error ? error.message : '提问失败'
      messages.value.push({
        id: nextLocalId('local-error'),
        sessionId: currentSessionId.value,
        role: 'ASSISTANT',
        content: `提问失败：${message}`,
        citations: [],
        tools: [],
        steps: [],
        errorCode: error instanceof BizError ? String(error.code) : undefined
      })
      return false
    } finally {
      asking.value = false
    }
  }

  /**
   * 重命名会话
   *
   * @param sessionId 会话ID
   * @param title     新标题
   */
  async function rename(sessionId: string, title: string): Promise<void> {
    await renameSession(sessionId, { title })
    await loadSessions()
  }

  /**
   * 删除会话
   *
   * @param sessionId 会话ID
   */
  async function remove(sessionId: string): Promise<void> {
    await deleteSession(sessionId)
    if (currentSessionId.value === sessionId) {
      startNewSession()
    }
    await loadSessions()
  }

  /** 清空当前会话的上下文（保留会话本身） */
  async function clearContext(): Promise<void> {
    if (!currentSessionId.value) {
      startNewSession()
      return
    }
    await clearSessionMessages(currentSessionId.value)
    messages.value = []
    rateLimitTip.value = ''
    await loadSessions()
  }

  /** 显式新建一个空会话（仅用于"新建会话"按钮需要立刻出现在列表里的场景） */
  async function createEmptySession(): Promise<void> {
    const session = await createSession({})
    await loadSessions()
    await selectSession(session.id)
  }

  /**
   * 清空全部会话状态
   *
   * 登出 / 切换账号 / 令牌失效时调用：会话列表、当前会话、消息流（含引用来源与
   * Agent 轨迹）都属于**上一账号的权限上下文**，必须整体丢弃，
   * 否则换账号后仍能在页面上看到上一账号的数据。
   */
  function reset(): void {
    sessions.value = []
    currentSessionId.value = ''
    messages.value = []
    loadingSessions.value = false
    loadingMessages.value = false
    asking.value = false
    rateLimitTip.value = ''
  }

  return {
    sessions,
    currentSessionId,
    currentSession,
    messages,
    loadingSessions,
    loadingMessages,
    asking,
    rateLimitTip,
    loadSessions,
    selectSession,
    startNewSession,
    createEmptySession,
    send,
    rename,
    remove,
    clearContext,
    reset
  }
})
