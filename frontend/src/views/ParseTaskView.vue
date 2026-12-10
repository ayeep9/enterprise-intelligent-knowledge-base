<template>
  <!-- 【P2-16】解析任务列表：仅管理员可见（页面权限 parse:task:list，见 router/index.ts） -->
  <div class="parse-task-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>解析任务调度</span>
          <el-tag type="info" effect="plain">手动刷新 · 不做自动轮询</el-tag>
        </div>
      </template>

      <el-form :model="query" inline label-width="80px">
        <el-form-item label="知识库">
          <el-select v-model="query.kbId" placeholder="全部" clearable filterable style="width: 200px">
            <el-option v-for="kb in knowledgeBases" :key="kb.id" :label="kb.name" :value="kb.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="文档ID">
          <el-input v-model="query.docId" placeholder="精确匹配文档ID" clearable style="width: 200px" />
        </el-form-item>
        <el-form-item label="任务状态">
          <el-select v-model="query.taskStatus" placeholder="全部" clearable style="width: 150px">
            <el-option
              v-for="item in PARSE_TASK_STATUS_OPTIONS"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="创建时间">
          <el-date-picker
            v-model="timeRange"
            type="datetimerange"
            range-separator="至"
            start-placeholder="开始时间"
            end-placeholder="结束时间"
            value-format="YYYY-MM-DD HH:mm:ss"
            style="width: 340px"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :icon="Search" @click="handleSearch">查询</el-button>
          <el-button :icon="Refresh" @click="handleReset">重置</el-button>
          <el-button :icon="RefreshRight" @click="loadData">刷新</el-button>
        </el-form-item>
      </el-form>

      <el-table v-loading="loading" :data="rows" row-key="id" border>
        <el-table-column prop="id" label="任务ID" width="200" show-overflow-tooltip />
        <el-table-column label="文档名称" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.docName || `文档#${row.docId}` }}</template>
        </el-table-column>
        <el-table-column label="知识库" width="160" show-overflow-tooltip>
          <template #default="{ row }">{{ row.kbName || (row.kbId ? `知识库#${row.kbId}` : '-') }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <el-tag :type="parseTaskStatusTagType(row.taskStatus)" size="small" effect="light">
              {{ row.statusDesc || parseTaskStatusText(row.taskStatus) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="重试次数" width="110" align="center">
          <template #default="{ row }">{{ row.retryCount ?? 0 }} / {{ row.maxRetry ?? '-' }}</template>
        </el-table-column>
        <el-table-column prop="nextExecuteTime" label="下次执行时间" width="180">
          <template #default="{ row }">{{ row.nextExecuteTime || '-' }}</template>
        </el-table-column>
        <el-table-column prop="createTime" label="创建时间" width="180" />
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">详情</el-button>
            <el-button
              v-if="canRetry"
              link
              type="warning"
              :disabled="!canRetryTask(row.taskStatus)"
              @click="handleRetry(row)"
            >
              手动重试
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

    <el-dialog v-model="detailVisible" title="解析任务详情" width="860px">
      <el-descriptions v-if="detail" :column="2" border>
        <el-descriptions-item label="任务ID">{{ detail.id }}</el-descriptions-item>
        <el-descriptions-item label="文档ID">{{ detail.docId }}</el-descriptions-item>
        <el-descriptions-item label="文档名称">{{ detail.docName || '-' }}</el-descriptions-item>
        <el-descriptions-item label="知识库">{{ detail.kbName || detail.kbId || '-' }}</el-descriptions-item>
        <el-descriptions-item label="任务状态">
          <el-tag :type="parseTaskStatusTagType(detail.taskStatus)" size="small" effect="light">
            {{ detail.statusDesc || parseTaskStatusText(detail.taskStatus) }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="重试次数">
          {{ detail.retryCount ?? 0 }} / {{ detail.maxRetry ?? '-' }}
        </el-descriptions-item>
        <el-descriptions-item label="下次执行时间">{{ detail.nextExecuteTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="执行耗时">{{ detail.durationMs ?? '-' }} ms</el-descriptions-item>
        <el-descriptions-item label="开始时间">{{ detail.startedAt || '-' }}</el-descriptions-item>
        <el-descriptions-item label="结束时间">{{ detail.finishedAt || '-' }}</el-descriptions-item>
        <el-descriptions-item label="创建时间">{{ detail.createTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="更新时间">{{ detail.updateTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="失败原因" :span="2">
          <pre class="stack">{{ detail.errorMsg || '-' }}</pre>
        </el-descriptions-item>
        <el-descriptions-item label="错误堆栈" :span="2">
          <pre class="stack">{{ detail.errorStack || '-' }}</pre>
        </el-descriptions-item>
      </el-descriptions>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-16】解析任务调度页面（RuoYi-Vue 风格）
 *
 * 权限标识：`parse:task:list`（页面/查询/详情）、`parse:task:retry`（手动重试），仅 ROLE_ADMIN。
 *
 * 刻意不做自动轮询：任务表是运维视角的数据，页面刷新是"人想知道当前状态"的动作；
 * 定时轮询会在后台页面停留时持续打接口，把任务表读成热点（与 P2-14 审计页面同一取舍）。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, RefreshRight, Search } from '@element-plus/icons-vue'
import { getParseTask, pageParseTasks, retryParseTask } from '@/api/parseTask'
import { listKnowledgeBases } from '@/api/knowledgebase'
import { useUserStore } from '@/stores/user'
import type { KnowledgeBase } from '@/types/knowledgebase'
import {
  canRetryTask,
  PARSE_TASK_STATUS_OPTIONS,
  parseTaskStatusTagType,
  parseTaskStatusText,
  type ParseTaskItem,
  type ParseTaskStatus
} from '@/types/parseTask'

const userStore = useUserStore()
/** 按钮级权限：无 parse:task:retry 时整个"手动重试"按钮隐藏 */
const canRetry = computed(() => userStore.hasPermission('parse:task:retry'))

const loading = ref(false)
const rows = ref<ParseTaskItem[]>([])
const total = ref(0)
const knowledgeBases = ref<KnowledgeBase[]>([])
const timeRange = ref<[string, string] | null>(null)

const detailVisible = ref(false)
const detail = ref<ParseTaskItem | null>(null)

const query = reactive<{
  kbId: string | number | null
  docId: string
  taskStatus: ParseTaskStatus | null
  current: number
  size: number
}>({ kbId: null, docId: '', taskStatus: null, current: 1, size: 10 })

/**
 * 文档ID只接受数字，避免把非法输入直接发给后端
 *
 * @returns 合法的文档ID或 null
 */
function normalizedDocId(): string | number | null {
  const value = query.docId?.trim()
  if (!value) {
    return null
  }
  return /^\d+$/.test(value) ? value : null
}

async function loadData() {
  loading.value = true
  try {
    const page = await pageParseTasks({
      kbId: query.kbId ?? null,
      docId: normalizedDocId(),
      taskStatus: query.taskStatus ?? null,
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
  loadData()
}

function handleReset() {
  query.kbId = null
  query.docId = ''
  query.taskStatus = null
  timeRange.value = null
  query.current = 1
  query.size = 10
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

async function openDetail(row: ParseTaskItem) {
  detail.value = row
  detailVisible.value = true
  try {
    // 列表不返回 error_stack（体量大），详情接口才带完整堆栈
    detail.value = await getParseTask(row.id)
  } catch {
    // 详情失败时保留列表数据
  }
}

/** 手动重试：二次确认 → 重置计数并重新入队 → 刷新列表 */
async function handleRetry(row: ParseTaskItem) {
  const docLabel = row.docName || `文档#${row.docId}`
  try {
    await ElMessageBox.confirm(
      `将把「${docLabel}」的解析任务重置为排队（重试次数清零、清空错误现场）并立即重新入队，确认继续？`,
      '手动重试确认',
      { type: 'warning', confirmButtonText: '确认重试', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await retryParseTask(row.id)
    ElMessage.success('已重置并重新入队')
    loadData()
  } catch {
    // 错误提示已由请求层统一处理
  }
}

onMounted(async () => {
  loadData()
  try {
    knowledgeBases.value = await listKnowledgeBases()
  } catch {
    // 知识库下拉失败不影响任务查询
  }
})
</script>

<style scoped>
.parse-task-view {
  padding: 16px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.stack {
  background: var(--el-fill-color-light);
  border-radius: 4px;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.6;
  margin: 0;
  max-height: 240px;
  overflow: auto;
  padding: 8px;
  white-space: pre-wrap;
  word-break: break-all;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
