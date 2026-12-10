<template>
  <div class="msg-list">
    <EmptyState
      v-if="messages.length === 0 && !asking"
      description="还没有消息。直接在下方输入问题，系统会自动创建会话；追问会自动带上上一轮问题。"
    />

    <div
      v-for="message in messages"
      :key="message.id"
      class="msg"
      :class="message.role === 'USER' ? 'msg--user' : 'msg--assistant'"
    >
      <div class="msg-bubble" :class="{ 'msg-bubble--error': Boolean(message.errorCode) }">
        <div class="msg-content">{{ message.content }}</div>

        <!-- 助手消息：引用来源 + 工具链 + 轨迹入口 -->
        <template v-if="message.role === 'ASSISTANT'">
          <div v-if="message.citations.length > 0" class="msg-citations">
            <span class="msg-block-label">引用来源</span>
            <el-tag
              v-for="(citation, index) in message.citations"
              :key="`${message.id}-cite-${index}`"
              class="citation-tag"
              size="small"
              type="success"
              effect="plain"
            >
              《{{ citation.docName }}》{{ formatScore(citation.score) }}
            </el-tag>
          </div>

          <div class="msg-meta">
            <el-tag v-for="tool in message.tools" :key="`${message.id}-${tool}`" size="small" type="info">
              {{ tool }}
            </el-tag>
            <span v-if="message.rounds !== undefined" class="text-muted">
              {{ message.rounds }} 轮 · {{ formatDuration(message.elapsedMs) }}
            </span>
            <el-button
              v-if="message.steps.length > 0"
              link
              type="primary"
              size="small"
              @click="emit('showTrace', message)"
            >
              查看 Agent 轨迹（{{ message.steps.length }} 步）
            </el-button>

            <!-- 【P4-03】检索反馈：按历史ID绑定；历史未落库时禁用并说明原因 -->
            <span class="msg-feedback">
              <el-tooltip
                :content="message.historyId ? '这条回答对你有帮助' : '本轮未生成检索历史，暂不能反馈'"
                placement="top"
              >
                <el-button
                  link
                  size="small"
                  :type="feedbackOf(message.id) === 'like' ? 'success' : 'default'"
                  :disabled="!message.historyId"
                  @click="emit('feedback', message, 'like')"
                >
                  👍 有帮助
                </el-button>
              </el-tooltip>
              <el-tooltip
                :content="message.historyId ? '这条回答没解决问题' : '本轮未生成检索历史，暂不能反馈'"
                placement="top"
              >
                <el-button
                  link
                  size="small"
                  :type="feedbackOf(message.id) === 'dislike' ? 'danger' : 'default'"
                  :disabled="!message.historyId"
                  @click="emit('feedback', message, 'dislike')"
                >
                  👎 没帮助
                </el-button>
              </el-tooltip>
            </span>
          </div>
        </template>
      </div>
    </div>

    <div v-if="asking" class="msg msg--assistant">
      <div class="msg-bubble">
        <el-icon class="is-loading"><Loading /></el-icon>
        <span class="thinking">正在检索知识库并执行工具…</span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { ChatMessage } from '@/types/chat'
import { formatDuration, formatScore } from '@/utils/format'
import EmptyState from '@/components/base/EmptyState.vue'

/**
 * 消息列表（业务组件）
 *
 * 展示对话流；助手消息附带引用来源、工具链、轮数与耗时，
 * 并通过事件把"查看轨迹"交给页面处理（轨迹数据量较大，用抽屉承载）。
 */
const props = defineProps<{
  messages: ChatMessage[]
  asking: boolean
  /** 【P4-03】已提交的反馈：message.id → like/dislike（用于按钮高亮） */
  feedback?: Record<string, string>
}>()

/**
 * 【P4-03】取某条消息已提交的反馈类型。
 *
 * @param messageId 消息ID
 * @returns 反馈类型；未提交或未启用反馈时为 undefined
 */
function feedbackOf(messageId: string): string | undefined {
  return props.feedback?.[messageId]
}

const emit = defineEmits<{
  showTrace: [message: ChatMessage]
  feedback: [message: ChatMessage, type: 'like' | 'dislike']
}>()
</script>

<style scoped>
.msg-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 12px;
}

.msg {
  display: flex;
}

.msg--user {
  justify-content: flex-end;
}

.msg--assistant {
  justify-content: flex-start;
}

.msg-bubble {
  max-width: 78%;
  padding: 10px 12px;
  background-color: #ffffff;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
}

.msg--user .msg-bubble {
  background-color: #ecf5ff;
  border-color: #b3d8ff;
}

.msg-bubble--error {
  border-color: #fbc4c4;
  background-color: #fef0f0;
}

.msg-content {
  font-size: 14px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}

.msg-citations {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 10px;
}

.msg-block-label {
  color: #909399;
  font-size: 12px;
}

.citation-tag {
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
}

.msg-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
  font-size: 12px;
}

.thinking {
  margin-left: 6px;
  color: #909399;
  font-size: 13px;
}

/* 【P4-03】反馈按钮组：无历史ID时禁用，避免提交裸 ID */
.msg-feedback {
  display: inline-flex;
  gap: 4px;
  margin-left: 8px;
}
</style>
