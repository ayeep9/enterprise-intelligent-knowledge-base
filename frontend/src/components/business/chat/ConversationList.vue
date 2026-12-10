<template>
  <div class="conv-list">
    <div class="conv-head">
      <span class="conv-title">会话</span>
      <el-button link type="primary" size="small" :loading="loading" @click="emit('create')">
        <el-icon><Plus /></el-icon>
        <span>新建</span>
      </el-button>
    </div>

    <el-scrollbar class="conv-scroll">
      <el-empty v-if="sessions.length === 0" description="暂无会话，提问即自动创建" :image-size="60" />
      <div
        v-for="item in sessions"
        :key="item.id"
        class="conv-item"
        :class="{ 'conv-item--active': item.id === currentId }"
        @click="emit('select', item.id)"
      >
        <div class="conv-item__main">
          <div class="conv-item__title">{{ item.title || '新会话' }}</div>
          <div class="conv-item__sub text-muted">
            {{ item.messageCount }} 条 · {{ formatDateTime(item.updatedAt) }}
          </div>
        </div>
        <div class="conv-item__actions">
          <el-button link size="small" @click.stop="handleRename(item)">
            <el-icon><Edit /></el-icon>
          </el-button>
          <el-button link type="danger" size="small" @click.stop="handleRemove(item)">
            <el-icon><Delete /></el-icon>
          </el-button>
        </div>
      </div>
    </el-scrollbar>
  </div>
</template>

<script setup lang="ts">
import { ElMessage, ElMessageBox } from 'element-plus'
import type { ChatSession } from '@/types/chat'
import { formatDateTime } from '@/utils/format'

/**
 * 会话列表（业务组件）
 *
 * 只负责展示与交互，重命名/删除的具体请求由页面（store）处理，
 * 组件保持"事件上抛"，便于复用与测试。
 */
defineProps<{
  sessions: ChatSession[]
  currentId: string
  loading: boolean
}>()

const emit = defineEmits<{
  select: [sessionId: string]
  create: []
  rename: [sessionId: string, title: string]
  remove: [sessionId: string]
}>()

/**
 * 重命名会话
 *
 * @param session 会话
 */
async function handleRename(session: ChatSession): Promise<void> {
  try {
    const result = await ElMessageBox.prompt('请输入新的会话标题', '重命名', {
      inputValue: session.title,
      inputValidator: (value) => (value && value.trim().length > 0 ? true : '标题不能为空'),
      confirmButtonText: '保存'
    })
    emit('rename', session.id, result.value.trim())
  } catch {
    // 取消
  }
}

/**
 * 删除会话
 *
 * @param session 会话
 */
async function handleRemove(session: ChatSession): Promise<void> {
  try {
    await ElMessageBox.confirm(`确认删除会话「${session.title || '新会话'}」？消息将一并删除。`, '提示', {
      type: 'warning'
    })
  } catch {
    return
  }
  ElMessage.success('会话已删除')
  emit('remove', session.id)
}
</script>

<style scoped>
.conv-list {
  display: flex;
  flex-direction: column;
  height: 100%;
  border-right: 1px solid #e4e7ed;
}

.conv-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 40px;
  padding: 0 12px;
  border-bottom: 1px solid #e4e7ed;
}

.conv-title {
  font-weight: 600;
}

.conv-scroll {
  flex: 1;
  overflow: hidden;
}

.conv-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 12px;
  cursor: pointer;
  border-bottom: 1px solid #f2f3f5;
}

.conv-item:hover {
  background-color: #f5f7fa;
}

.conv-item--active {
  background-color: #ecf5ff;
}

.conv-item__main {
  flex: 1;
  min-width: 0;
}

.conv-item__title {
  overflow: hidden;
  font-size: 13px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.conv-item__sub {
  margin-top: 2px;
  font-size: 12px;
}

.conv-item__actions {
  display: none;
  flex-shrink: 0;
}

.conv-item:hover .conv-item__actions {
  display: flex;
}
</style>
