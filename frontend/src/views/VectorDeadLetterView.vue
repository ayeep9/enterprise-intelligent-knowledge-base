<template>
  <!-- 【P2-03】向量死信管理：仅管理员可见（页面权限 vector:dl:list，见 router/index.ts） -->
  <div class="vector-dead-letter-view">
    <el-card shadow="never" class="search-card">
      <el-form :model="query" inline label-width="86px">
        <el-form-item label="状态">
          <el-select v-model="query.status" placeholder="全部" clearable style="width: 130px">
            <el-option label="待重试" :value="0" />
            <el-option label="已成功" :value="1" />
            <el-option label="已归档" :value="2" />
          </el-select>
        </el-form-item>
        <el-form-item label="知识库ID">
          <el-input v-model="query.kbId" placeholder="精确匹配" clearable style="width: 170px" />
        </el-form-item>
        <el-form-item label="文档ID">
          <el-input v-model="query.docId" placeholder="精确匹配" clearable style="width: 170px" />
        </el-form-item>
        <el-form-item label="创建时间">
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

      <!-- 【P2-10】批量操作下拉：按权限码显示；无 vector:dl:batch 则看不到归档/删除 -->
      <div v-if="canRetry || canBatch" class="batch-bar">
        <el-dropdown :disabled="selectedRows.length === 0" @command="handleBatchCommand">
          <el-button type="warning" :disabled="selectedRows.length === 0" :loading="batchLoading">
            批量操作（已选 {{ selectedRows.length }} 条）<el-icon><ArrowDown /></el-icon>
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-if="canRetry" command="retry">批量重试</el-dropdown-item>
              <el-dropdown-item v-if="canBatch" command="archive">批量归档</el-dropdown-item>
              <el-dropdown-item v-if="canBatch" command="remove" divided>批量删除（不可逆）</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <span class="batch-tip">
          单次最多 {{ BATCH_MAX }} 条；批量重试仅执行"已归档"状态，其它状态会被如实跳过
        </span>
      </div>
    </el-card>

    <el-card shadow="never">
      <el-table
        v-loading="loading"
        :data="rows"
        row-key="id"
        border
        @selection-change="handleSelectionChange"
      >
        <!-- 【P2-10】多选：批量归档/删除需要对任意状态可选，批量重试在提交时自动过滤非归档 -->
        <el-table-column v-if="canRetry || canBatch" type="selection" width="46" />
        <el-table-column prop="kbId" label="知识库ID" min-width="150" show-overflow-tooltip />
        <el-table-column prop="docId" label="文档ID" min-width="150" show-overflow-tooltip />
        <el-table-column prop="chunkIds" label="分片ID列表" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.chunkIds || '-' }}</template>
        </el-table-column>
        <el-table-column prop="retryCount" label="重试次数" width="90" align="center" />
        <el-table-column prop="maxRetry" label="最大重试" width="90" align="center" />
        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <!-- 状态标签：待重试(蓝) / 成功(绿) / 归档(红) -->
            <el-tag :type="statusTagType(row.status)" effect="light">
              {{ row.statusDesc || statusText(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="errorMsg" label="错误信息" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">{{ row.errorMsg || '-' }}</template>
        </el-table-column>
        <el-table-column prop="nextRetryTime" label="下次重试时间" width="170">
          <template #default="{ row }">{{ row.nextRetryTime || '-' }}</template>
        </el-table-column>
        <el-table-column prop="createTime" label="创建时间" width="170" />
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">查看详情</el-button>
            <!-- 仅归档状态行显示重试按钮，且需 vector:dl:retry -->
            <el-button
              v-if="canRetry && row.status === 2"
              link
              type="warning"
              @click="handleRetry(row)"
            >
              重试
            </el-button>
          </template>
        </el-table-column>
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

    <!-- 【P2-11】清理管理：无 vector:dl:clean 权限则整块隐藏 -->
    <el-card v-if="canClean" shadow="never" class="clean-card">
      <template #header>
        <div class="card-header">
          <span>清理管理（死信历史自动清理）</span>
          <el-tag :type="cleanConfig?.enabled ? 'info' : 'danger'" effect="plain">
            {{ cleanConfig?.enabled ? '自动清理已启用' : '自动清理已关闭' }}
          </el-tag>
        </div>
      </template>

      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="清理只删除死信历史行（kb_vector_delete_dl）"
        :description="cleanConfig?.rule || '正在加载清理规则…'"
      />

      <el-descriptions :column="4" border size="small" class="status-desc">
        <el-descriptions-item label="清理计划">
          <div
            v-for="(line, index) in scheduleLines"
            :key="`cron-line-${index}`"
            class="cron-line"
            :class="{ 'cron-line--warn': scheduleWarning }"
          >
            {{ line }}
          </div>
          <div class="cron-raw text-muted">原始表达式 {{ cleanConfig?.cron || '-' }}</div>
        </el-descriptions-item>
        <el-descriptions-item label="保留策略">
          成功 {{ cleanConfig?.successRetainDays ?? '-' }} 天 / 归档 {{ cleanConfig?.archivedRetainDays ?? '-' }} 天 /
          失败保留 {{ cleanConfig?.failedKeepCount ?? '-' }} 条
        </el-descriptions-item>
        <el-descriptions-item label="运行状态">
          <el-tag :type="cleanConfig?.running ? 'warning' : 'success'" size="small" effect="light">
            {{ cleanConfig?.running ? '执行中' : '空闲' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="单次上限">{{ cleanConfig?.maxRowsPerRun ?? '-' }} 行</el-descriptions-item>
      </el-descriptions>
      <div v-if="cleanConfig?.lastMessage" class="message">{{ cleanConfig.lastMessage }}</div>

      <div class="action-bar">
        <el-button
          type="danger"
          plain
          :loading="cleanRunning"
          :disabled="cleanConfig?.running || !cleanConfig?.enabled"
          @click="handleCleanRun"
        >
          手动执行清理
        </el-button>
        <el-button :icon="Refresh" @click="loadClean">刷新清理状态</el-button>
      </div>

      <el-table v-loading="cleanLoading" :data="cleanLogs" size="small" border>
        <el-table-column prop="startedAt" label="清理时间" min-width="170" />
        <el-table-column prop="triggerType" label="触发方式" width="100" align="center" />
        <el-table-column label="删除成功/归档" width="130" align="center">
          <template #default="{ row }">
            <el-tag type="success" size="small" effect="plain">{{ row.deletedSuccess }}</el-tag>
            <el-tag type="warning" size="small" effect="plain" style="margin-left: 4px">{{ row.deletedArchived }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="keptFailed" label="保留失败" width="90" align="center" />
        <el-table-column label="截断" width="70" align="center">
          <template #default="{ row }">
            <el-tag :type="row.truncated ? 'danger' : 'success'" size="small" effect="plain">
              {{ row.truncated ? '是' : '否' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90" align="center">
          <template #default="{ row }">
            <el-tag :type="row.status === 'COMPLETED' ? 'success' : 'danger'" size="small" effect="light">
              {{ row.status === 'COMPLETED' ? '完成' : '异常' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="durationMs" label="耗时(ms)" width="100" align="center" />
        <el-table-column prop="errorMsg" label="错误信息" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.errorMsg || '-' }}</template>
        </el-table-column>
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, sizes, prev, pager, next"
        :total="cleanTotal"
        :current-page="cleanQuery.current"
        :page-size="cleanQuery.size"
        :page-sizes="[10, 20, 50]"
        @current-change="handleCleanPageChange"
        @size-change="handleCleanSizeChange"
      />
    </el-card>

    <!-- 【P2-10】批量任务进度与结果汇总 -->
    <el-dialog v-model="batchDialogVisible" title="批量任务执行情况" width="820px">
      <template v-if="batchTask">
        <!-- 【P2-29】接入异步任务中心时的提示与快捷跳转 -->
        <el-alert
          v-if="batchTask.asyncTaskId"
          class="async-task-alert"
          type="success"
          :closable="false"
          show-icon
          title="任务已提交至后台异步任务，可前往异步任务页面查看进度"
        >
          <template #default>
            <div class="async-task-line">
              <span class="mono">任务ID：{{ batchTask.asyncTaskId }}</span>
              <el-button link type="primary" size="small" @click="openAsyncTask(batchTask.asyncTaskId)">
                查看任务详情
              </el-button>
            </div>
          </template>
        </el-alert>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="任务ID">{{ batchTask.taskId }}</el-descriptions-item>
          <el-descriptions-item label="任务类型">
            {{ batchTask.type === 'RETRY' ? '批量重试' : batchTask.type === 'ARCHIVE' ? '批量归档' : '批量删除' }}
          </el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="batchTask.status === 'RUNNING' ? 'warning' : 'success'" effect="light">
              {{ batchTask.status === 'RUNNING' ? '执行中' : '已完成' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="已处理 / 总数">
            {{ batchTask.processed }} / {{ batchTask.total }}
          </el-descriptions-item>
          <el-descriptions-item label="成功 / 失败 / 跳过">
            <el-tag type="success" size="small" effect="plain">{{ batchTask.success }}</el-tag>
            <el-tag type="danger" size="small" effect="plain" style="margin-left: 6px">{{ batchTask.failed }}</el-tag>
            <el-tag type="info" size="small" effect="plain" style="margin-left: 6px">{{ batchTask.skipped }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="开始时间">{{ batchTask.startTime || '-' }}</el-descriptions-item>
        </el-descriptions>

        <el-progress
          class="progress"
          :percentage="batchPercent"
          :status="batchTask.status === 'RUNNING' ? undefined : batchTask.failed > 0 ? 'exception' : 'success'"
          :stroke-width="14"
        />
        <div class="message">{{ batchTask.message || '执行中…' }}</div>

        <div class="log-title">执行明细（失败/跳过优先展示）</div>
        <el-table :data="batchTask.results" size="small" max-height="260" border>
          <el-table-column prop="id" label="死信ID" min-width="150" show-overflow-tooltip />
          <el-table-column prop="docId" label="文档ID" min-width="150" show-overflow-tooltip />
          <el-table-column label="结果" width="90" align="center">
            <template #default="{ row }">
              <el-tag :type="row.success ? 'success' : row.executed ? 'danger' : 'info'" size="small" effect="light">
                {{ row.success ? '成功' : row.executed ? '失败' : '跳过' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="message" label="说明" min-width="260" show-overflow-tooltip />
        </el-table>
      </template>
      <template #footer>
        <el-button @click="batchDialogVisible = false">关闭</el-button>
        <el-button v-if="batchTask && batchTask.status === 'COMPLETED'" type="primary" @click="loadData">
          刷新列表
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="detailVisible" title="死信详情" width="760px">
      <el-descriptions v-if="detail" :column="2" border>
        <el-descriptions-item label="死信ID">{{ detail.id }}</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="statusTagType(detail.status)" effect="light">
            {{ detail.statusDesc || statusText(detail.status) }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="知识库ID">{{ detail.kbId ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="文档ID">{{ detail.docId }}</el-descriptions-item>
        <el-descriptions-item label="切片ID列表" :span="2">
          {{ detail.chunkIds || '-' }}
        </el-descriptions-item>
        <el-descriptions-item label="已重试次数">{{ detail.retryCount }}</el-descriptions-item>
        <el-descriptions-item label="最大重试次数">{{ detail.maxRetry }}</el-descriptions-item>
        <el-descriptions-item label="下次重试时间">{{ detail.nextRetryTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="创建时间">{{ detail.createTime }}</el-descriptions-item>
        <el-descriptions-item label="最近失败原因" :span="2">
          {{ detail.errorMsg || '-' }}
        </el-descriptions-item>
      </el-descriptions>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
        <el-button
          v-if="canRetry && detail && detail.status === 2"
          type="warning"
          @click="handleRetryFromDetail"
        >
          重试该条
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-03】向量死信管理页面（RuoYi-Vue 风格）
 *
 * 权限标识（后端 sys_permission.perm_code）：
 *   - vector:dl:list   页面与列表/详情接口（仅 ROLE_ADMIN）
 *   - vector:dl:retry  单条/批量重试按钮与接口（仅 ROLE_ADMIN）
 * 两层控制：页面级由 router meta.permission 拦截，按钮级由 hasPermission 决定显隐。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, Refresh, Search } from '@element-plus/icons-vue'
import { getDeadLetter, pageDeadLetters, retryDeadLetter } from '@/api/vectorDeadLetter'
import {
  batchArchiveDeadLetters,
  batchRemoveDeadLetters,
  batchRetryDeadLetters,
  getBatchTaskStatus
} from '@/api/vectorDeadLetterBatch'
import { getCleanConfig, pageCleanLogs, runClean } from '@/api/vectorDeadLetterClean'
import { useRoute, useRouter } from 'vue-router'
import { cronLines, isCronWarning } from '@/utils/cron'
import { useUserStore } from '@/stores/user'
import type {
  DeadLetterBatchTask,
  VectorDeadLetterItem,
  VectorDeadLetterQuery,
  VectorDlCleanConfig,
  VectorDlCleanLog
} from '@/types/vectorDeadLetter'

/** 批量操作单次上限（与后端 kb.vector.dl.batch.max-size 默认值保持一致） */
const BATCH_MAX = 50

const userStore = useUserStore()
const route = useRoute()
const router = useRouter()

/**
 * 【P2-29】从异步任务详情跳转过来时带的知识库ID（向量死信任务资源跳转）
 *
 * 该参数用于自动填充"知识库ID"筛选条件，跳转后即按该库过滤死信列表。
 */
const locatedKbId = computed(() => {
  const value = route.query.kbId
  return typeof value === 'string' && value ? value : ''
})
/** 按钮级权限：无 vector:dl:retry 则隐藏重试与批量重试 */
const canRetry = computed(() => userStore.hasPermission('vector:dl:retry'))

const loading = ref(false)
const batchLoading = ref(false)
const rows = ref<VectorDeadLetterItem[]>([])
const total = ref(0)
const selectedRows = ref<VectorDeadLetterItem[]>([])
const timeRange = ref<[string, string] | null>(null)

const detailVisible = ref(false)
const detail = ref<VectorDeadLetterItem | null>(null)

const query = reactive<VectorDeadLetterQuery>({
  status: null,
  kbId: null,
  docId: null,
  current: 1,
  size: 10
})

/**
 * 状态标签类型：待重试=蓝色(primary)、成功=绿色(success)、归档=红色(danger)
 *
 * @param status 状态值
 * @returns Element Plus tag type
 */
function statusTagType(status: number): 'primary' | 'success' | 'danger' | 'info' {
  if (status === 0) return 'primary'
  if (status === 1) return 'success'
  if (status === 2) return 'danger'
  return 'info'
}

/**
 * 状态文本兜底
 *
 * @param status 状态值
 * @returns 文本
 */
function statusText(status: number): string {
  if (status === 0) return '待重试'
  if (status === 1) return '已成功'
  if (status === 2) return '已归档'
  return '未知'
}

/** 【P2-10】按钮级权限：无 vector:dl:batch 则不展示批量归档/删除 */
const canBatch = computed(() => userStore.hasPermission('vector:dl:batch'))

/** 【P2-10】批量任务状态（异步任务，轮询进度） */
const batchDialogVisible = ref(false)
const batchTask = ref<DeadLetterBatchTask | null>(null)
let batchTimer: number | undefined

/** 批量任务进度百分比 */
const batchPercent = computed(() => {
  const task = batchTask.value
  if (!task || !task.total) {
    return 0
  }
  return Math.min(100, Math.round((task.processed / task.total) * 100))
})

function handleSelectionChange(selection: VectorDeadLetterItem[]) {
  selectedRows.value = selection
}

/** 组装查询参数（空字符串转 null，避免后端按 "null" 过滤） */
function buildQuery(): VectorDeadLetterQuery {
  const toId = (value: unknown) => {
    const text = String(value ?? '').trim()
    if (!text) return null
    return /^\d+$/.test(text) ? (text as unknown as number) : null
  }
  return {
    status: query.status ?? null,
    kbId: toId(query.kbId),
    docId: toId(query.docId),
    startTime: timeRange.value?.[0] ?? null,
    endTime: timeRange.value?.[1] ?? null,
    current: query.current,
    size: query.size
  }
}

/** 加载列表 */
async function loadData() {
  loading.value = true
  try {
    const page = await pageDeadLetters(buildQuery())
    rows.value = page.records ?? []
    total.value = page.total ?? 0
    selectedRows.value = []
  } finally {
    loading.value = false
  }
}

function handleSearch() {
  query.current = 1
  loadData()
}

function handleReset() {
  query.status = null
  query.kbId = null
  query.docId = null
  query.current = 1
  query.size = 10
  timeRange.value = null
  loadData()
}

function handlePageChange(current: number) {
  query.current = current
  loadData()
}

function handleSizeChange(size: number) {
  query.size = size
  query.current = 1
  loadData()
}

/**
 * 打开详情弹窗
 *
 * @param row 行数据
 */
async function openDetail(row: VectorDeadLetterItem) {
  detail.value = row
  detailVisible.value = true
  try {
    detail.value = await getDeadLetter(row.id)
  } catch {
    // 详情失败时保留列表数据，不打断操作
  }
}

/**
 * 单条重试（二次确认 → 执行 → 结果提示）
 *
 * @param row 行数据
 */
async function handleRetry(row: VectorDeadLetterItem) {
  try {
    await ElMessageBox.confirm(
      `确认对文档 ${row.docId} 重新执行向量删除？该操作会调用 Milvus，仅在归档状态的死信上可用。`,
      '重试确认',
      { type: 'warning', confirmButtonText: '确认重试', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    const result = await retryDeadLetter(row.id)
    if (result.success) {
      ElMessage.success(result.message || '重试成功')
    } else {
      ElMessage.error(result.message || '重试失败')
    }
    detailVisible.value = false
    await loadData()
  } catch (error) {
    ElMessage.error((error as Error).message || '重试失败')
  }
}

/** 详情弹窗内的重试 */
async function handleRetryFromDetail() {
  if (detail.value) {
    await handleRetry(detail.value)
  }
}

/**
 * 【P2-10】批量操作入口：按 command 分发（retry/archive/remove），
 * 二次确认后提交异步任务，并轮询任务进度接口展示成功/失败/跳过与失败明细。
 *
 * @param command 操作类型
 */
async function handleBatchCommand(command: string) {
  const ids = selectedRows.value.map((row) => row.id)
  if (ids.length === 0) {
    ElMessage.warning('请先勾选死信记录')
    return
  }
  if (ids.length > BATCH_MAX) {
    ElMessage.warning(`单次最多 ${BATCH_MAX} 条，当前已选 ${ids.length} 条`)
    return
  }

  const archivedCount = selectedRows.value.filter((row) => row.status === 2).length
  const filtered = command === 'retry' ? ids.length - archivedCount : 0
  const typeText = command === 'retry' ? '批量重试' : command === 'archive' ? '批量归档' : '批量删除（不可逆）'
  const tip =
    command === 'retry'
      ? `将提交 ${ids.length} 条，其中 ${filtered} 条非"已归档"状态会被自动跳过。`
      : command === 'archive'
        ? `将把 ${ids.length} 条死信置为已归档（已归档记录会自动跳过）。`
        : `将物理删除 ${ids.length} 条死信记录，删除后不可恢复！`

  try {
    await ElMessageBox.confirm(`${tip}确认执行${typeText}？`, `${typeText}确认`, {
      type: 'warning',
      confirmButtonText: '确认执行',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }

  batchLoading.value = true
  try {
    batchTask.value =
      command === 'retry'
        ? await batchRetryDeadLetters(ids)
        : command === 'archive'
          ? await batchArchiveDeadLetters(ids)
          : await batchRemoveDeadLetters(ids)
    batchDialogVisible.value = true
    // 【P2-29】接入任务中心时提示"已提交至后台异步任务"，并给出任务详情跳转
    ElMessage.success(batchTask.value?.asyncTaskId
      ? '任务已提交至后台异步任务，可前往异步任务页面查看进度'
      : '批量任务已创建，正在异步执行')
    startBatchPolling()
  } catch (error) {
    ElMessage.error((error as Error).message || '批量操作提交失败')
  } finally {
    batchLoading.value = false
  }
}

/**
 * 【P2-29】跳转到对应的异步任务详情（任务页面按 taskId 参数自动打开详情弹窗）
 *
 * @param taskId 异步任务中心任务ID
 */
function openAsyncTask(taskId: string | null | undefined): void {
  if (!taskId) {
    return
  }
  batchDialogVisible.value = false
  void router.push({ path: '/async-task', query: { taskId } })
}

/** 轮询批量任务进度（每 1.5s，任务结束后刷新列表） */
function startBatchPolling() {
  stopBatchPolling()
  batchTimer = window.setInterval(async () => {
    const taskId = batchTask.value?.taskId
    if (!taskId) {
      stopBatchPolling()
      return
    }
    try {
      batchTask.value = await getBatchTaskStatus(taskId)
      if (batchTask.value.status === 'COMPLETED') {
        stopBatchPolling()
        await loadData()
      }
    } catch {
      stopBatchPolling()
    }
  }, 1500)
}

/** 停止轮询 */
function stopBatchPolling() {
  if (batchTimer) {
    window.clearInterval(batchTimer)
    batchTimer = undefined
  }
}

/**
 * 【P2-11】清理管理：加载配置与日志、手动触发清理
 */
const canClean = computed(() => userStore.hasPermission('vector:dl:clean'))
const cleanConfig = ref<VectorDlCleanConfig | null>(null)

/** 【P4-03】cron 展示行（后端描述优先，本地兜底） */
const scheduleLines = computed<string[]>(() =>
  cronLines(cleanConfig.value?.cron, cleanConfig.value?.cronDescription)
)

/** 【P4-03】是否为"无法解析/未配置"这类异常提示 */
const scheduleWarning = computed<boolean>(() => isCronWarning(scheduleLines.value))
const cleanLogs = ref<VectorDlCleanLog[]>([])
const cleanTotal = ref(0)
const cleanLoading = ref(false)
const cleanRunning = ref(false)
const cleanQuery = reactive({ current: 1, size: 10 })
let cleanTimer: number | undefined

/** 加载清理配置与日志 */
async function loadClean() {
  try {
    cleanConfig.value = await getCleanConfig()
  } catch {
    // 配置加载失败不打断页面
  }
  cleanLoading.value = true
  try {
    const page = await pageCleanLogs(cleanQuery.current, cleanQuery.size)
    cleanLogs.value = page.records ?? []
    cleanTotal.value = page.total ?? 0
  } finally {
    cleanLoading.value = false
  }
}

/** 手动触发清理（二次确认 → 异步启动 → 轮询） */
async function handleCleanRun() {
  try {
    await ElMessageBox.confirm(
      '清理将【物理删除】到期的死信历史记录（成功记录按保留天数、归档记录超期且不在最近保留条数内），'
        + '不会影响向量库与知识库业务数据。该操作不可撤销，确认执行？',
      '手动清理确认',
      { type: 'warning', confirmButtonText: '确认清理', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  cleanRunning.value = true
  try {
    cleanConfig.value = await runClean()
    ElMessage.success('清理任务已启动，正在异步执行')
    startCleanPolling()
  } catch (error) {
    ElMessage.error((error as Error).message || '触发清理失败')
  } finally {
    cleanRunning.value = false
  }
}

/** 轮询清理状态，结束后刷新日志 */
function startCleanPolling() {
  stopCleanPolling()
  cleanTimer = window.setInterval(async () => {
    try {
      cleanConfig.value = await getCleanConfig()
      if (!cleanConfig.value.running) {
        stopCleanPolling()
        await loadClean()
      }
    } catch {
      stopCleanPolling()
    }
  }, 1500)
}

/** 停止清理状态轮询 */
function stopCleanPolling() {
  if (cleanTimer) {
    window.clearInterval(cleanTimer)
    cleanTimer = undefined
  }
}

function handleCleanPageChange(current: number) {
  cleanQuery.current = current
  loadClean()
}

function handleCleanSizeChange(size: number) {
  cleanQuery.size = size
  cleanQuery.current = 1
  loadClean()
}

onMounted(loadData)

onMounted(async () => {
  // 【P2-29】带 kbId 跳转进来时自动按该知识库筛选
  if (locatedKbId.value) {
    query.kbId = locatedKbId.value
  }
  if (canClean.value) {
    loadClean()
  }
})

onBeforeUnmount(() => {
  stopBatchPolling()
  stopCleanPolling()
})
</script>

<style scoped>
.vector-dead-letter-view {
  padding: 16px;
}

.search-card {
  margin-bottom: 12px;
}

.batch-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding-top: 4px;
  border-top: 1px dashed var(--el-border-color-lighter);
}

.batch-tip {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.async-task-alert {
  margin-bottom: 12px;
}

.async-task-line {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 4px;
}


/* 【P4-03】cron 逐行展示 */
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
}
</style>
