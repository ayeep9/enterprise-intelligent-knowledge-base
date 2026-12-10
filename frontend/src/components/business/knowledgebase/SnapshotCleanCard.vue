<template>
  <!-- 【P2-22】快照管理卡片：展示全局清理配置 + 手动清理入口（权限 doc:snapshot:clean） -->
  <el-card class="snapshot-clean-card" shadow="never">
    <template #header>
      <div class="card-header">
        <span class="card-title">快照管理</span>
        <el-tag :type="config?.enabled ? 'success' : 'info'" size="small" effect="plain">
          {{ config?.enabled ? '自动清理已启用' : '自动清理已关闭' }}
        </el-tag>
      </div>
    </template>

    <el-row :gutter="16">
      <el-col :xs="24" :sm="8">
        <div class="metric">
          <div class="metric__label">快照保留天数</div>
          <div class="metric__value">{{ config ? config.retainDays : '-' }}</div>
          <div class="metric__extra text-muted">超过该天数的旧快照会被清理</div>
        </div>
      </el-col>
      <el-col :xs="24" :sm="8">
        <div class="metric">
          <div class="metric__label">单文档最大版本数</div>
          <div class="metric__value">{{ config ? config.maxCountPerDoc : '-' }}</div>
          <div class="metric__extra text-muted">超出则自动删最早，最新一条始终保留</div>
        </div>
      </el-col>
      <el-col :xs="24" :sm="8">
        <div class="metric">
          <div class="metric__label">定时清理</div>
          <!-- 【P4-03】逐行渲染友好文本：原始 cron 里的空格在窄卡片里会折行，看上去像排版错乱 -->
          <div class="metric__value metric__value--small">
            <div
              v-for="(line, index) in scheduleLines"
              :key="`cron-line-${index}`"
              class="cron-line"
              :class="{ 'cron-line--warn': scheduleWarning }"
            >
              {{ line }}
            </div>
          </div>
          <div class="metric__extra text-muted">
            原始表达式 <code class="cron-raw">{{ config?.cron || '-' }}</code>
          </div>
          <div class="metric__extra text-muted">
            批大小 {{ config?.batchSize ?? '-' }} 行/批 ·
            {{ config?.running ? '当前有任务运行中' : '当前无任务运行' }}
          </div>
        </div>
      </el-col>
    </el-row>

    <div v-if="config?.rule" class="rule text-muted">{{ config.rule }}</div>

    <!-- 【P2-23】知识库级策略隔离说明 -->
    <el-alert
      v-if="kbScopedSummary"
      class="scope-alert"
      type="info"
      :closable="false"
      show-icon
      :title="kbScopedSummary"
    />

    <div class="actions">
      <el-button type="primary" :loading="starting" @click="handleClean">
        <el-icon><Delete /></el-icon>
        <span>手动清理快照</span>
      </el-button>
      <el-button :loading="loading" @click="loadConfig">刷新配置</el-button>
      <span class="text-muted">手动清理为异步任务，点击后在弹窗查看进度与统计</span>
    </div>
  </el-card>

  <!-- 清理进度弹窗：待清理 / 已清理 -->
  <el-dialog
    v-model="dialogVisible"
    title="快照清理进度"
    width="620px"
    :close-on-click-modal="false"
    @closed="stopPolling"
  >
    <el-descriptions :column="2" border size="small">
      <el-descriptions-item label="任务ID">{{ task?.taskId || '-' }}</el-descriptions-item>
      <el-descriptions-item label="触发方式">{{ triggerText }}</el-descriptions-item>
      <el-descriptions-item label="状态">
        <el-tag :type="statusTagType" size="small" effect="light">{{ statusText }}</el-tag>
      </el-descriptions-item>
      <el-descriptions-item label="耗时">{{ task?.durationMs != null ? task.durationMs + ' ms' : '-' }}</el-descriptions-item>
      <el-descriptions-item label="待清理">{{ task?.candidateTotal ?? 0 }} 条</el-descriptions-item>
      <el-descriptions-item label="已清理">{{ task?.deletedTotal ?? 0 }} 条</el-descriptions-item>
      <el-descriptions-item label="其中过期清理">{{ task?.deletedExpired ?? 0 }} 条</el-descriptions-item>
      <el-descriptions-item label="其中超限清理">{{ task?.deletedOverLimit ?? 0 }} 条</el-descriptions-item>
      <!-- 【P2-23】按知识库策略执行的统计 -->
      <el-descriptions-item label="按策略执行的库">{{ task?.kbScanned ?? 0 }} 个</el-descriptions-item>
      <el-descriptions-item label="跳过（已关闭快照）">{{ task?.kbSkipped ?? 0 }} 个</el-descriptions-item>
      <el-descriptions-item label="其中独立策略库">{{ task?.kbCustomized ?? 0 }} 个</el-descriptions-item>
      <el-descriptions-item label="策略作用域">{{ task?.policyScope || '-' }}</el-descriptions-item>
    </el-descriptions>

    <el-progress
      v-if="task?.status === 'RUNNING'"
      class="progress"
      :percentage="percent"
      :indeterminate="true"
      :duration="2"
      :show-text="false"
    />

    <el-alert
      v-if="task?.message"
      class="result-alert"
      :type="task.status === 'FAILED' ? 'error' : task.status === 'REJECTED' ? 'warning' : 'success'"
      :closable="false"
      show-icon
      :title="task.message"
    />

    <div class="text-muted result-tip">
      说明：清理只删除历史版本记录，不影响当前生效文档、切片、向量与对象存储中的原始文件；
      每个文档最新的一条快照永不删除，因此清理后仍会保留每个文档至少一个版本。
    </div>

    <template #footer>
      <el-button @click="dialogVisible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
/**
 * 【P2-22】知识库页【快照管理】卡片。
 *
 * <p>【P4-03】cron 展示：优先用后端下发的 {@code cronDescription}（逐行），缺失时用
 * {@code utils/cron.ts} 本地兜底；原始表达式移到次要位置用等宽字体展示，避免空格折行。
 *
 * <p>职责：展示全局清理配置（保留天数 / 单文档最大版本 / 定时 cron），
 * 提供手动清理入口，并在弹窗里轮询任务进度、展示"待清理 / 已清理"统计。</p>
 *
 * <p>权限：组件本身由父页面按 {@code doc:snapshot:clean} 决定是否渲染，
 * 这里不再自己查权限（避免两处判断不一致）。</p>
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete } from '@element-plus/icons-vue'
import { getSnapshotCleanConfig, getSnapshotCleanStatus, runSnapshotClean } from '@/api/docSnapshot'
import type { DocSnapshotCleanConfig, DocSnapshotCleanTask } from '@/types/docSnapshot'
import type { KnowledgeBase } from '@/types/knowledgebase'
import { cronLines, isCronWarning } from '@/utils/cron'

/** 进度轮询间隔（毫秒） */
/** 【P4-03】cron 展示行（后端描述优先，本地兜底） */
const scheduleLines = computed<string[]>(() => cronLines(config.value?.cron, config.value?.cronDescription))

/** 【P4-03】是否为"无法解析/未配置"这类异常提示 */
const scheduleWarning = computed<boolean>(() => isCronWarning(scheduleLines.value))

const POLL_INTERVAL_MS = 1500

const props = defineProps<{
  /** 知识库列表（用于统计"部分知识库存在独立快照策略"） */
  knowledgeBases?: KnowledgeBase[]
}>()

const loading = ref(false)
const starting = ref(false)
const config = ref<DocSnapshotCleanConfig | null>(null)

const dialogVisible = ref(false)
const task = ref<DocSnapshotCleanTask | null>(null)

/** 轮询定时器（弹窗关闭与组件卸载都要清理，避免泄漏） */
let timer: ReturnType<typeof setInterval> | undefined

/**
 * 【P2-23】知识库级策略隔离说明。
 *
 * 统计"关闭快照"与"配置了独立上限/天数"的知识库数量，提示运维：
 * 全局配置只是默认值，实际清理会按各知识库自己的策略执行。
 */
const kbScopedSummary = computed(() => {
  const list = props.knowledgeBases ?? []
  if (list.length === 0) {
    return ''
  }
  const disabled = list.filter((item) => item.snapshotEnabled === 0).length
  const customized = list.filter(
    (item) => item.snapshotMaxCount != null || item.snapshotRetainDays != null
  ).length
  if (disabled === 0 && customized === 0) {
    return '当前所有知识库均使用全局快照策略（未单独配置）。'
  }
  const parts: string[] = []
  if (customized > 0) {
    parts.push(`${customized} 个知识库配置了独立的快照上限/保留天数`)
  }
  if (disabled > 0) {
    parts.push(`${disabled} 个知识库已关闭文档快照（不生成也不清理）`)
  }
  return `部分知识库存在独立快照策略：${parts.join('；')}。全局配置仅对未单独配置的知识库生效。`
})

const triggerText = computed(() => (task.value?.trigger === 'MANUAL' ? '手动触发' : '定时任务'))
const statusText = computed(() => {
  switch (task.value?.status) {
    case 'RUNNING':
      return '清理中'
    case 'COMPLETED':
      return '已完成'
    case 'FAILED':
      return '失败'
    case 'REJECTED':
      return '未启动'
    default:
      return '-'
  }
})
const statusTagType = computed(() => {
  switch (task.value?.status) {
    case 'RUNNING':
      return 'warning'
    case 'COMPLETED':
      return 'success'
    case 'FAILED':
      return 'danger'
    default:
      return 'info'
  }
})
/** 进度百分比：以"已清理 / 待清理"估算（候选为 0 时按 100% 处理） */
const percent = computed(() => {  const candidate = task.value?.candidateTotal ?? 0
  const deleted = task.value?.deletedTotal ?? 0
  if (candidate <= 0) {
    return 100
  }
  return Math.min(100, Math.round((deleted / candidate) * 100))
})

/** 加载全局配置 */
async function loadConfig(): Promise<void> {  loading.value = true
  try {
    config.value = await getSnapshotCleanConfig()
  } finally {
    loading.value = false
  }
}

/**
 * 手动清理：先二次确认（写操作），再轮询进度
 */
async function handleClean(): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `将按当前配置清理历史快照（保留 ${config.value?.retainDays ?? '-'} 天内、`
        + `每个文档最多 ${config.value?.maxCountPerDoc ?? '-'} 个版本）。`
        + '只删除历史版本记录，不影响当前文档、切片、向量与原始文件。确认执行？',
      '手动清理确认',
      { type: 'warning', confirmButtonText: '确认清理', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  starting.value = true
  try {
    const started = await runSnapshotClean()
    task.value = started
    dialogVisible.value = true
    if (started.status === 'REJECTED') {
      ElMessage.warning(started.message || '清理任务未能启动')
      return
    }
    startPolling(started.taskId)
  } finally {
    starting.value = false
  }
}

/**
 * 开始轮询进度
 *
 * @param taskId 任务ID
 */
function startPolling(taskId?: string): void {
  stopPolling()
  if (!taskId) {
    return
  }
  timer = setInterval(async () => {
    try {
      const latest = await getSnapshotCleanStatus(taskId)
      task.value = latest
      if (latest.status !== 'RUNNING') {
        stopPolling()
        await loadConfig()
      }
    } catch {
      // 轮询失败静默处理：下一次继续（请求层已按需提示）
    }
  }, POLL_INTERVAL_MS)
}

/** 停止轮询 */
function stopPolling(): void {
  if (timer) {
    clearInterval(timer)
    timer = undefined
  }
}

onMounted(loadConfig)
onBeforeUnmount(stopPolling)
</script>

<style scoped>
.snapshot-clean-card {
  margin-bottom: 16px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.card-title {
  font-weight: 600;
}

.metric__label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.metric__value {
  margin: 6px 0 4px;
  font-size: 24px;
  font-weight: 600;
  line-height: 1.2;
}

.metric__value--small {
  font-size: 16px;
}

.metric__extra {
  font-size: 12px;
}

.rule {
  margin-top: 12px;
  font-size: 12px;
  line-height: 1.7;
}

.scope-alert {
  margin-top: 12px;
}

.actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 14px;
}

.progress {
  margin-top: 12px;
}

.result-alert {
  margin-top: 12px;
}

.result-tip {
  margin-top: 10px;
  font-size: 12px;
  line-height: 1.7;
}

/* 【P4-03】cron 逐行展示：每行独立，窄容器里不再出现莫名其妙的折行 */
.cron-line {
  line-height: 1.5;
  white-space: nowrap;
}

.cron-line--warn {
  color: var(--el-color-warning);
}

.cron-raw {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
  font-size: 12px;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--el-fill-color-light);
}
</style>
