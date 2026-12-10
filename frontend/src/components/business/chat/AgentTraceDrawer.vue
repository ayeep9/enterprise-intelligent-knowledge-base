<template>
  <el-drawer
    :model-value="modelValue"
    title="Agent 执行轨迹"
    size="560px"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert
      class="card-gap"
      type="info"
      :closable="false"
      show-icon
      title="为什么保留轨迹"
      description="结论可信度来自可核对：这里能看到每一轮的思考、调用的工具、参数与观测结果。"
    />

    <el-empty v-if="steps.length === 0" description="本轮没有工具调用轨迹" />
    <el-timeline v-else>
      <el-timeline-item
        v-for="step in steps"
        :key="step.round"
        :type="step.success ? 'primary' : 'danger'"
        :timestamp="`第 ${step.round} 轮`"
        placement="top"
      >
        <div class="step-tool">
          <el-tag size="small" effect="dark" :type="step.success ? 'primary' : 'danger'">
            {{ step.toolName || '未调用工具' }}
          </el-tag>
          <span class="text-muted step-status">{{ step.success ? '成功' : '失败' }}</span>
        </div>
        <div v-if="step.thought" class="step-block">
          <div class="step-label">思考</div>
          <div class="step-text">{{ step.thought }}</div>
        </div>
        <div v-if="step.arguments && Object.keys(step.arguments).length > 0" class="step-block">
          <div class="step-label">参数</div>
          <pre class="step-code">{{ JSON.stringify(step.arguments) }}</pre>
        </div>
        <div v-if="step.observation" class="step-block">
          <div class="step-label">观测</div>
          <div class="step-text">{{ step.observation }}</div>
        </div>
      </el-timeline-item>
    </el-timeline>
  </el-drawer>
</template>

<script setup lang="ts">
import type { StepTrace } from '@/types/chat'

/**
 * Agent 执行轨迹（业务组件）
 *
 * 轨迹内容较长（含参数与观测），用抽屉展示避免把对话流撑得过宽；
 * 这里只做展示，不参与任何请求。
 */
defineProps<{
  modelValue: boolean
  steps: StepTrace[]
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
}>()
</script>

<style scoped>
.step-tool {
  display: flex;
  align-items: center;
  gap: 8px;
}

.step-status {
  font-size: 12px;
}

.step-block {
  margin-top: 6px;
}

.step-label {
  color: #909399;
  font-size: 12px;
}

.step-text {
  margin-top: 2px;
  font-size: 13px;
  white-space: pre-wrap;
  word-break: break-word;
}

.step-code {
  margin: 2px 0 0;
  padding: 6px 8px;
  background-color: #f5f7fa;
  border-radius: 4px;
  font-family: Consolas, Monaco, 'Courier New', monospace;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
