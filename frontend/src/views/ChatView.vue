<template>
  <div class="chat-page">
    <!-- 左侧会话列表 -->
    <div class="chat-aside">
      <ConversationList
        :sessions="chatStore.sessions"
        :current-id="chatStore.currentSessionId"
        :loading="chatStore.loadingSessions"
        @select="handleSelect"
        @create="handleCreate"
        @rename="handleRename"
        @remove="handleRemove"
      />
    </div>

    <!-- 右侧对话区 -->
    <div class="chat-main">
      <div class="chat-header">
        <div class="chat-header__title">
          <span>{{ chatStore.currentSession?.title || '新会话' }}</span>
          <span v-if="chatStore.currentSessionId" class="text-muted chat-header__id">
            {{ chatStore.currentSessionId }}
          </span>
        </div>
        <div class="chat-header__actions">
          <el-button
            link
            type="primary"
            size="small"
            :disabled="chatStore.messages.length === 0"
            @click="handleClearContext"
          >
            清空上下文
          </el-button>
        </div>
      </div>

      <div ref="scrollRef" class="chat-scroll">
        <MessageList
          :messages="chatStore.messages"
          :asking="chatStore.asking"
          :feedback="submittedFeedback"
          @show-trace="handleShowTrace"
          @feedback="handleFeedback"
        />
      </div>

      <!-- 限流提示：429 时不仅弹窗，还在对话区留一条可见提示，并提供重试入口 -->
      <el-alert
        v-if="chatStore.rateLimitTip"
        class="chat-limit"
        type="warning"
        :closable="false"
        show-icon
        :title="chatStore.rateLimitTip"
        description="请求已被后端限流（HTTP 429）。等待时间较短时前端会自动退避重试；超过阈值则需要你手动重试。"
      >
        <template #default>
          <el-button size="small" type="warning" :loading="chatStore.asking" @click="handleRetry">
            重试上一条提问
          </el-button>
        </template>
      </el-alert>

      <ChatInput
        :loading="chatStore.asking"
        @send="handleSend"
      />
    </div>

    <AgentTraceDrawer v-model="traceVisible" :steps="traceSteps" />
  </div>
</template>

<script setup lang="ts">
import { nextTick, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useChatStore } from '@/stores/chat'
import type { ChatMessage, StepTrace } from '@/types/chat'
import ConversationList from '@/components/business/chat/ConversationList.vue'
import MessageList from '@/components/business/chat/MessageList.vue'
import ChatInput from '@/components/business/chat/ChatInput.vue'
import AgentTraceDrawer from '@/components/business/chat/AgentTraceDrawer.vue'
import { submitRagFeedback } from '@/api/ragFeedback'
import type { RagFeedbackType } from '@/types/ragFeedback'

/**
 * 对话问答页
 *
 * 多轮对话的上下文由后端（Redis 会话）维护：本页只负责
 * ① 会话的切换与管理；② 消息流展示（引用来源 + Agent 轨迹）；
 * ③ 限流的可见提示与重试入口。
 */
const chatStore = useChatStore()

const scrollRef = ref<HTMLElement>()
const traceVisible = ref(false)
const traceSteps = ref<StepTrace[]>([])
/** 最近一次提问，用于限流后的手动重试 */
const lastQuery = ref('')

/** 【P4-03】已提交的反馈：message.id → like/dislike（按钮高亮用） */
const submittedFeedback = ref<Record<string, RagFeedbackType>>({})

/**
 * 【P4-03】提交检索反馈（点赞/点踩，可选备注）。
 *
 * <p>反馈绑定在 {@code historyId} 上——这是问答链路本轮落库的检索历史主键，
 * 后端按 (用户, 历史) 唯一约束 upsert，重复点不会产生脏数据。</p>
 *
 * @param message 助手消息
 * @param type    反馈类型
 */
async function handleFeedback(message: ChatMessage, type: 'like' | 'dislike'): Promise<void> {
  if (!message.historyId) {
    ElMessage.warning('本轮未生成检索历史，暂不能提交反馈')
    return
  }
  let comment: string | null = null
  try {
    const result = await ElMessageBox.prompt(
      type === 'like' ? '可以补充一句"哪里有帮助"（可留空）' : '可以补充一句"哪里没帮到"（可留空）',
      type === 'like' ? '点赞' : '点踩',
      {
        confirmButtonText: '提交',
        cancelButtonText: '取消',
        inputType: 'textarea',
        inputPlaceholder: '最多 500 字，可留空',
        inputValidator: (value: string) => (value ?? '').length <= 500 || '最多 500 字'
      }
    )
    comment = result.value?.trim() ? result.value.trim() : null
  } catch {
    // 用户点了取消：不提交，也不提示（取消不是错误）
    return
  }
  try {
    await submitRagFeedback(message.historyId, type, comment)
    submittedFeedback.value = { ...submittedFeedback.value, [message.id]: type }
    ElMessage.success('反馈已提交，感谢')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '反馈提交失败，请稍后重试')
  }
}

onMounted(async () => {
  await chatStore.loadSessions()
  const first = chatStore.sessions[0]
  if (first) {
    await chatStore.selectSession(first.id)
  }
  await scrollToBottom()
})

// 新消息或"正在思考"时滚到底部，保证最新内容始终可见
watch(
  () => [chatStore.messages.length, chatStore.asking],
  () => {
    void scrollToBottom()
  }
)

/** 滚动到底部 */
async function scrollToBottom(): Promise<void> {
  await nextTick()
  const el = scrollRef.value
  if (el) {
    el.scrollTop = el.scrollHeight
  }
}

/**
 * 切换会话
 *
 * @param sessionId 会话ID
 */
async function handleSelect(sessionId: string): Promise<void> {
  if (sessionId === chatStore.currentSessionId) {
    return
  }
  await chatStore.selectSession(sessionId)
  await scrollToBottom()
}

/** 新建会话（本地置空；后端在首次提问时自动创建） */
function handleCreate(): void {
  chatStore.startNewSession()
  ElMessage.success('已切换到新会话，提问后将自动创建')
}

/**
 * 重命名会话
 *
 * @param sessionId 会话ID
 * @param title     新标题
 */
async function handleRename(sessionId: string, title: string): Promise<void> {
  await chatStore.rename(sessionId, title)
}

/**
 * 删除会话
 *
 * @param sessionId 会话ID
 */
async function handleRemove(sessionId: string): Promise<void> {
  await chatStore.remove(sessionId)
}

/** 清空当前会话上下文（保留会话本身） */
async function handleClearContext(): Promise<void> {
  try {
    await ElMessageBox.confirm(
      '清空后本会话不再带上历史上下文（追问将无法关联上文），会话本身保留。是否继续？',
      '提示',
      { type: 'warning' }
    )
  } catch {
    return
  }
  await chatStore.clearContext()
  ElMessage.success('上下文已清空')
}

/**
 * 发送提问
 *
 * @param text 问题内容
 */
async function handleSend(text: string): Promise<void> {
  lastQuery.value = text
  await chatStore.send(text)
  await scrollToBottom()
}

/** 限流后重试上一条提问 */
async function handleRetry(): Promise<void> {
  if (!lastQuery.value) {
    return
  }
  chatStore.rateLimitTip = ''
  await handleSend(lastQuery.value)
}

/**
 * 打开 Agent 轨迹抽屉
 *
 * @param message 助手消息
 */
function handleShowTrace(message: ChatMessage): void {
  traceSteps.value = message.steps
  traceVisible.value = true
}
</script>

<style scoped>
.chat-page {
  display: flex;
  height: calc(100vh - 152px);
  background-color: #ffffff;
  border: 1px solid #e4e7ed;
  border-radius: 4px;
}

.chat-aside {
  width: 260px;
  flex-shrink: 0;
}

.chat-main {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
}

.chat-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 44px;
  padding: 0 12px;
  border-bottom: 1px solid #e4e7ed;
}

.chat-header__title {
  display: flex;
  align-items: baseline;
  gap: 8px;
  font-weight: 600;
}

.chat-header__id {
  font-size: 12px;
  font-weight: 400;
}

.chat-scroll {
  flex: 1;
  overflow-y: auto;
  background-color: #f5f7fa;
}

.chat-limit {
  margin: 8px 12px 0;
}
</style>
