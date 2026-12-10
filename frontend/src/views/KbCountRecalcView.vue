<template>
  <!-- 【P2-08】知识库计数修复：仅管理员可见（页面权限 kb:count:recalc，见 router/index.ts） -->
  <div class="kb-count-recalc-view">
    <el-card shadow="never" class="header-card">
      <template #header>
        <div class="card-header">
          <span>知识库计数修复</span>
          <el-tag :type="status.running ? 'warning' : 'success'" effect="light">
            {{ status.running ? '任务运行中' : '空闲' }}
          </el-tag>
        </div>
      </template>

      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="重算属于高开销操作"
        description="全量重算会逐个知识库统计存活文档行数并覆盖 Redis 与数据库计数，建议在业务低峰期执行。同一时间只允许一个重算任务运行。"
      />

      <el-form :inline="true" class="recalc-form">
        <el-form-item label="知识库">
          <el-select
            v-model="selectedKbId"
            placeholder="留空 = 全量重算"
            clearable
            filterable
            :disabled="status.running"
            style="width: 280px"
          >
            <el-option
              v-for="item in knowledgeBases"
              :key="item.id"
              :label="`${item.name}（ID:${item.id}｜当前计数 ${item.docCount ?? 0}）`"
              :value="item.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button
            v-if="canRecalc"
            type="primary"
            :loading="submitting"
            :disabled="status.running"
            @click="handleStart"
          >
            {{ selectedKbId ? '开始单库重算' : '开始全量重算' }}
          </el-button>
          <el-button :icon="Refresh" @click="refresh">刷新状态</el-button>
        </el-form-item>
      </el-form>

      <!-- 进度区域 -->
      <el-descriptions :column="4" border size="small">
        <el-descriptions-item label="任务模式">
          {{ modeText(status.mode) }}
        </el-descriptions-item>
        <el-descriptions-item label="已完成 / 总数">
          {{ status.processed }} / {{ status.total }}
        </el-descriptions-item>
        <el-descriptions-item label="修正 / 失败">
          <el-tag type="success" size="small" effect="plain">{{ status.fixed }}</el-tag>
          <el-tag type="danger" size="small" effect="plain" style="margin-left: 6px">{{ status.failed }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="开始时间">
          {{ status.startTime || '-' }}
        </el-descriptions-item>
      </el-descriptions>

      <el-progress
        class="progress"
        :percentage="percentage"
        :status="status.failed > 0 ? 'exception' : status.running ? undefined : 'success'"
        :stroke-width="14"
      />
      <div v-if="status.message" class="message">{{ status.message }}</div>

      <div class="log-title">执行日志</div>
      <pre class="log-box">{{ (status.logs || []).join('\n') || '（暂无日志）' }}</pre>
    </el-card>

    <el-card shadow="never" class="history-card">
      <template #header><span>历史任务摘要</span></template>
      <el-empty v-if="!status.history || status.history.length === 0" description="暂无历史任务" />
      <ul v-else class="history-list">
        <li v-for="(item, index) in status.history" :key="index">{{ item }}</li>
      </ul>
      <el-collapse v-if="status.archivedLastResult">
        <el-collapse-item title="最近一次任务存档（Redis，重启后仍可查看）" name="archive">
          <pre class="log-box">{{ status.archivedLastResult }}</pre>
        </el-collapse-item>
      </el-collapse>
    </el-card>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-08】知识库计数修复页面（RuoYi-Vue 风格）
 *
 * 权限标识（后端 sys_permission.perm_code）：
 *   - kb:count:recalc  页面、查询状态、单库/全量重算（仅 ROLE_ADMIN）
 * 两层控制：页面级由 router meta.permission 拦截，按钮级由 hasPermission 决定显隐。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { getRecalcStatus, recalcAllKb, recalcOneKb } from '@/api/kbCountRecalc'
import { listKnowledgeBases } from '@/api/knowledgebase'
import { useUserStore } from '@/stores/user'
import type { SnowflakeId } from '@/types/api'
import type { KbCountRecalcStatus } from '@/types/kbCountRecalc'
import type { KnowledgeBase } from '@/types/knowledgebase'

const userStore = useUserStore()
/** 按钮级权限：无 kb:count:recalc 则隐藏重算按钮 */
const canRecalc = computed(() => userStore.hasPermission('kb:count:recalc'))

const status = ref<KbCountRecalcStatus>({
  running: false,
  mode: null,
  kbId: null,
  total: 0,
  processed: 0,
  fixed: 0,
  failed: 0,
  startTime: null,
  endTime: null,
  message: null,
  logs: [],
  history: [],
  archivedLastResult: null
} as KbCountRecalcStatus)

const knowledgeBases = ref<KnowledgeBase[]>([])
const selectedKbId = ref<SnowflakeId | null>(null)
const submitting = ref(false)
let timer: number | undefined

const percentage = computed(() => {
  if (!status.value.total) {
    return status.value.running ? 0 : status.value.message ? 100 : 0
  }
  return Math.min(100, Math.round((status.value.processed / status.value.total) * 100))
})

/**
 * 任务模式文案
 *
 * @param mode 模式
 */
function modeText(mode: string | null): string {
  if (mode === 'SINGLE') return '单库重算'
  if (mode === 'ALL') return '全量重算'
  return '-'
}

/** 拉取任务状态与知识库列表 */
async function refresh() {
  try {
    status.value = await getRecalcStatus()
  } catch {
    // 轮询失败静默处理，避免打扰
  }
  if (knowledgeBases.value.length === 0) {
    try {
      // 知识库列表接口一次返回全部可见知识库（无分页参数）
      knowledgeBases.value = (await listKnowledgeBases()) ?? []
    } catch {
      // 列表失败不影响状态展示
    }
  }
}

/** 开始重算（二次确认 → 提交 → 轮询） */
async function handleStart() {
  const kbId = selectedKbId.value
  const isAll = !kbId
  try {
    await ElMessageBox.confirm(
      isAll
        ? '全量重算将逐个统计所有知识库的存活文档行数并覆盖数据库与 Redis 计数，开销较高，建议在业务低峰期执行。确认开始？'
        : `确认对知识库 ${kbId} 执行计数重算？将以存活文档行数为准覆盖数据库与 Redis 计数。`,
      isAll ? '全量重算确认' : '单库重算确认',
      { type: 'warning', confirmButtonText: '确认开始', cancelButtonText: '取消' }
    )
  } catch {
    return
  }

  submitting.value = true
  try {
    status.value = isAll ? await recalcAllKb() : await recalcOneKb(kbId as SnowflakeId)
    if (status.value.running) {
      ElMessage.success('全量重算已启动，页面将自动刷新进度')
    } else if (status.value.message && status.value.message.includes('未重复触发')) {
      ElMessage.warning(status.value.message)
    } else {
      ElMessage.success(status.value.message || '重算完成')
    }
    await refresh()
  } catch (error) {
    ElMessage.error((error as Error).message || '重算请求失败')
  } finally {
    submitting.value = false
  }
}

onMounted(() => {
  refresh()
  // 运行中每 2s 轮询一次进度；空闲时也保持低频刷新，便于多端查看
  timer = window.setInterval(() => {
    if (status.value.running) {
      refresh()
    }
  }, 2000)
})

onBeforeUnmount(() => {
  if (timer) {
    window.clearInterval(timer)
  }
})
</script>

<style scoped>
.kb-count-recalc-view {
  padding: 16px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.recalc-form {
  margin-top: 16px;
}

.progress {
  margin: 12px 0 4px;
}

.message {
  color: var(--el-text-color-regular);
  font-size: 13px;
  margin-bottom: 8px;
}

.log-title {
  font-weight: 600;
  margin: 10px 0 6px;
}

.log-box {
  background: var(--el-fill-color-light);
  border-radius: 4px;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.6;
  margin: 0;
  max-height: 260px;
  overflow: auto;
  padding: 10px;
  white-space: pre-wrap;
}

.history-card {
  margin-top: 12px;
}

.history-list {
  margin: 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.9;
}
</style>
