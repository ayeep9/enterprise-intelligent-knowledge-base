<template>
  <div class="chat-input">
    <el-input
      v-model="text"
      type="textarea"
      :rows="3"
      resize="none"
      maxlength="1000"
      show-word-limit
      :placeholder="placeholder"
      :disabled="disabled"
      @keydown.enter.exact.prevent="handleSend"
    />
    <div class="chat-input__footer">
      <span class="text-muted chat-input__tip">
        Enter 发送，Shift + Enter 换行；追问（如"那病假呢"）会自动带上上一轮问题
      </span>
      <el-button type="primary" :loading="loading" :disabled="disabled" @click="handleSend">
        <el-icon><Promotion /></el-icon>
        <span>发送</span>
      </el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'

/**
 * 对话输入框（业务组件）
 *
 * 只管输入与校验，发送动作上抛给页面/store；避免在展示组件里做网络请求。
 */
const props = defineProps<{
  loading: boolean
  disabled?: boolean
}>()

const emit = defineEmits<{
  send: [text: string]
}>()

const text = ref('')

const placeholder = computed(() =>
  props.disabled ? '请先选择或新建会话' : '请输入问题，例如：年假有几天'
)

/** 发送：空内容不发送，发送后清空输入框 */
function handleSend(): void {
  const value = text.value.trim()
  if (!value) {
    ElMessage.warning('请输入问题内容')
    return
  }
  if (props.loading) {
    return
  }
  emit('send', value)
  text.value = ''
}

/** 供页面在"重试"场景下回填内容 */
defineExpose({
  setText(value: string) {
    text.value = value
  }
})
</script>

<style scoped>
.chat-input {
  padding: 12px;
  background-color: #ffffff;
  border-top: 1px solid #e4e7ed;
}

.chat-input__footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
}

.chat-input__tip {
  font-size: 12px;
}
</style>
