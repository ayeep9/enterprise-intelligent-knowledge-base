<template>
  <!-- 【P2-09】知识库计数巡检：仅管理员可见（页面权限 kb:count:inspect，见 router/index.ts） -->
  <div class="kb-count-inspect-view">
    <el-card shadow="never" class="status-card">
      <template #header>
        <div class="card-header">
          <span>知识库计数巡检</span>
          <div>
            <el-tag :type="status.enabled ? 'info' : 'danger'" effect="plain" style="margin-right: 8px">
              {{ status.enabled ? '定时巡检已启用' : '定时巡检已关闭' }}
            </el-tag>
            <el-tag :type="status.running ? 'warning' : 'success'" effect="light">
              {{ status.running ? '巡检运行中' : '空闲' }}
            </el-tag>
          </div>
        </div>
      </template>

      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="巡检为只读操作"
        description="逐库比对「真实存活行数 / 数据库 doc_count / Redis 计数」，发现偏差只记录并告警，不会自动修复；修复请在【知识库计数修复】页面执行。"
      />

      <el-descriptions :column="4" border size="small" class="status-desc">
        <el-descriptions-item label="最近执行时间">
          {{ status.startTime || '-' }}
        </el-descriptions-item>
        <el-descriptions-item label="执行状态">
          {{ status.running ? '运行中' : status.endTime ? '已完成' : '未执行' }}
        </el-descriptions-item>
        <el-descriptions-item label="异常总数">
          <el-tag :type="status.anomalies > 0 ? 'danger' : 'success'" size="small" effect="plain">
            {{ status.anomalies }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="已处理 / 总数">
          {{ status.processed }} / {{ status.total }}
        </el-descriptions-item>
      </el-descriptions>

      <el-progress
        v-if="status.running"
        class="progress"
        :percentage="percentage"
        :stroke-width="14"
      />
      <div v-if="status.message" class="message">{{ status.message }}</div>

      <div class="action-bar">
        <el-button
          v-if="canInspect"
          type="primary"
          :icon="Search"
          :loading="submitting"
          :disabled="status.running"
          @click="handleRun"
        >
          手动执行巡检
        </el-button>
        <el-button :icon="Refresh" @click="loadAll">刷新</el-button>
        <el-button v-if="canInspect" type="warning" plain :icon="Tools" @click="gotoRecalc">
          去修复计数（计数修复页面）
        </el-button>
      </div>

      <el-collapse v-if="status.logs && status.logs.length">
        <el-collapse-item :title="`执行日志（${status.logs.length} 条）`" name="logs">
          <pre class="log-box">{{ status.logs.join('\n') }}</pre>
        </el-collapse-item>
      </el-collapse>
    </el-card>

    <el-card shadow="never">
      <template #header><span>巡检异常记录</span></template>

      <el-form :model="query" inline label-width="80px">
        <el-form-item label="知识库ID">
          <el-input v-model="query.kbId" placeholder="精确匹配" clearable style="width: 180px" />
        </el-form-item>
        <el-form-item label="巡检时间">
          <el-date-picker
            v-model="timeRange"
            type="datetimerange"
            range-separator="至"
            start-placeholder="开始时间"
            end-placeholder="结束时间"
            value-format="YYYY-MM-DD HH:mm:ss"
            style="width: 360px"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :icon="Search" @click="handleSearch">查询</el-button>
          <el-button :icon="Refresh" @click="handleReset">重置</el-button>
        </el-form-item>
      </el-form>

      <el-table v-loading="loading" :data="rows" border row-key="id">
        <el-table-column prop="kbId" label="知识库ID" min-width="150" show-overflow-tooltip />
        <el-table-column prop="aliveCount" label="真实行数" width="100" align="center" />
        <el-table-column prop="dbCount" label="DB计数" width="100" align="center" />
        <el-table-column label="Redis计数" width="110" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.redisCount === null || row.redisCount === undefined" type="danger" size="small" effect="plain">
              缺失
            </el-tag>
            <span v-else>{{ row.redisCount }}</span>
          </template>
        </el-table-column>
        <el-table-column label="偏差值" width="100" align="center">
          <template #default="{ row }">
            <el-tag type="danger" size="small" effect="light">{{ row.maxDeviation }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="inspectTime" label="发生时间" min-width="180" />
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, sizes, prev, pager, next, jumper"
        :total="total"
        :current-page="query.current"
        :page-size="query.size"
        :page-sizes="[10, 20, 50, 100]"
        @current-change="handlePageChange"
        @size-change="handleSizeChange"
      />
    </el-card>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-09】知识库计数巡检页面（RuoYi-Vue 风格）
 *
 * 权限标识：`kb:count:inspect`（页面级 meta.permission + 按钮级 hasPermission，仅 ROLE_ADMIN）。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Search, Tools } from '@element-plus/icons-vue'
import { getInspectStatus, pageInspectRecords, runInspect } from '@/api/kbCountInspect'
import { useUserStore } from '@/stores/user'
import type { KbCountInspectRecord, KbCountInspectStatus } from '@/types/kbCountInspect'

const router = useRouter()
const userStore = useUserStore()
/** 按钮级权限：无 kb:count:inspect 则隐藏触发按钮 */
const canInspect = computed(() => userStore.hasPermission('kb:count:inspect'))

const status = ref<KbCountInspectStatus>({
  running: false,
  enabled: true,
  trigger: null,
  total: 0,
  processed: 0,
  anomalies: 0,
  failed: 0,
  startTime: null,
  endTime: null,
  message: null,
  logs: []
})

const loading = ref(false)
const submitting = ref(false)
const rows = ref<KbCountInspectRecord[]>([])
const total = ref(0)
const timeRange = ref<[string, string] | null>(null)

const query = reactive({
  kbId: null as string | null,
  current: 1,
  size: 10
})

const percentage = computed(() => {
  if (!status.value.total) {
    return status.value.running ? 0 : 100
  }
  return Math.min(100, Math.round((status.value.processed / status.value.total) * 100))
})

/** 加载状态 + 异常记录列表 */
async function loadAll() {
  try {
    status.value = await getInspectStatus()
  } catch {
    // 轮询失败静默
  }
  await loadRecords()
}

/** 加载异常记录（分页 + 筛选） */
async function loadRecords() {
  loading.value = true
  try {
    const page = await pageInspectRecords({
      kbId: query.kbId && /^\d+$/.test(query.kbId) ? (query.kbId as unknown as number) : null,
      startTime: timeRange.value?.[0] ?? null,
      endTime: timeRange.value?.[1] ?? null,
      current: query.current,
      size: query.size
    })
    rows.value = page.records ?? []
    total.value = page.total ?? 0
  } finally {
    loading.value = false
  }
}

function handleSearch() {
  query.current = 1
  loadRecords()
}

function handleReset() {
  query.kbId = null
  query.current = 1
  query.size = 10
  timeRange.value = null
  loadRecords()
}

function handlePageChange(current: number) {
  query.current = current
  loadRecords()
}

function handleSizeChange(size: number) {
  query.size = size
  query.current = 1
  loadRecords()
}

/** 手动触发巡检（二次确认 → 异步启动 → 轮询） */
async function handleRun() {
  try {
    await ElMessageBox.confirm(
      '巡检会逐个统计知识库的存活文档行数并比对 Redis 与数据库计数，属于只读操作，但会占用少量数据库 IO，建议在业务低峰期执行。确认开始？',
      '巡检确认',
      { type: 'warning', confirmButtonText: '确认执行', cancelButtonText: '取消' }
    )
  } catch {
    return
  }

  submitting.value = true
  try {
    status.value = await runInspect()
    if (status.value.running) {
      ElMessage.success('巡检已启动，进度将自动刷新')
    } else {
      ElMessage.warning(status.value.message || '巡检未启动')
    }
    await loadAll()
  } catch (error) {
    ElMessage.error((error as Error).message || '触发巡检失败')
  } finally {
    submitting.value = false
  }
}

/** 跳转到 P2-08 计数修复页面 */
function gotoRecalc() {
  router.push({ name: 'KbCountRecalc' })
}

let timer: number | undefined

onMounted(() => {
  loadAll()
  timer = window.setInterval(() => {
    if (status.value.running) {
      loadAll()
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
.kb-count-inspect-view {
  padding: 16px;
}

.status-card {
  margin-bottom: 12px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.status-desc {
  margin-top: 16px;
}

.progress {
  margin: 12px 0 4px;
}

.message {
  color: var(--el-text-color-regular);
  font-size: 13px;
  margin: 6px 0;
}

.action-bar {
  margin: 12px 0;
}

.log-box {
  background: var(--el-fill-color-light);
  border-radius: 4px;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.6;
  margin: 0;
  max-height: 240px;
  overflow: auto;
  padding: 10px;
  white-space: pre-wrap;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
