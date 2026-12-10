<template>
  <!-- 【P2-26】异步任务管理：仅管理员与知识库管理员可见（页面级权限 async:task:list，见 router/index.ts） -->
  <div class="async-task-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>异步任务管理</span>
          <el-tag type="info" effect="plain">任务记录默认保留 30 天</el-tag>
        </div>
      </template>

      <el-form :model="query" inline label-width="80px">
        <el-form-item label="任务类型">
          <el-select v-model="query.taskType" placeholder="全部" clearable style="width: 180px">
            <el-option v-for="item in ASYNC_TASK_TYPES" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="query.status" placeholder="全部" clearable style="width: 140px">
            <el-option v-for="item in ASYNC_TASK_STATUSES" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="资源类型">
          <el-select v-model="query.resourceType" placeholder="全部" clearable style="width: 170px">
            <el-option
              v-for="item in ASYNC_TASK_RESOURCE_TYPES"
              :key="item.value"
              :label="item.label"
              :value="item.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="创建人">
          <el-input v-model="query.createBy" placeholder="精确匹配用户名" clearable style="width: 170px" />
        </el-form-item>
        <el-form-item label="创建时间">
          <el-date-picker
            v-model="timeRange"
            type="datetimerange"
            range-separator="至"
            start-placeholder="开始时间"
            end-placeholder="结束时间"
            value-format="YYYY-MM-DDTHH:mm:ss"
            style="width: 380px"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :icon="Search" :loading="loading" @click="handleSearch">查询</el-button>
          <el-button :icon="Refresh" @click="handleReset">重置</el-button>
        </el-form-item>
      </el-form>

      <el-table v-loading="loading" :data="rows" empty-text="暂无异步任务记录" border>
        <el-table-column prop="taskId" label="任务ID" min-width="230" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.taskId }}</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="160">
          <template #default="{ row }">{{ row.taskTypeName || row.taskType }}</template>
        </el-table-column>
        <el-table-column label="资源类型" width="110" align="center">
          <template #default="{ row }">
            <el-tag :type="row.resourceType ? 'primary' : 'info'" size="small" effect="plain">
              {{ row.resourceTypeName || '全局' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="资源ID" width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.resourceId ?? '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="tagOf(row.status)" size="small" effect="light">{{ labelOf(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="进度" min-width="180">
          <template #default="{ row }">
            <el-progress
              :percentage="row.progressPercent ?? 0"
              :status="progressStatus(row.status)"
              :stroke-width="12"
            />
            <div class="text-muted progress-detail">
              {{ row.processedCount ?? 0 }}/{{ row.totalCount ?? 0 }} 条
              <span v-if="row.failedCount">· 失败 {{ row.failedCount }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="创建人" width="110">
          <template #default="{ row }">{{ row.createBy || '-' }}</template>
        </el-table-column>
        <el-table-column label="创建时间" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createTime ?? undefined) }}</template>
        </el-table-column>
        <el-table-column label="结束时间" width="170">
          <template #default="{ row }">{{ row.endTime ? formatDateTime(row.endTime) : '-' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="140" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="handleDetail(row)">详情</el-button>
            <el-button
              v-if="canCancel"
              link
              type="danger"
              size="small"
              :disabled="!isCancellable(row.status)"
              @click="handleCancel(row)"
            >
              取消
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, sizes, prev, pager, next"
        :total="total"
        :current-page="query.current"
        :page-size="query.size"
        :page-sizes="[10, 20, 50]"
        @current-change="handlePageChange"
        @size-change="handleSizeChange"
      />
    </el-card>

    <!-- 任务详情 -->
    <el-dialog v-model="detailVisible" title="任务详情" width="820px" :close-on-click-modal="false" @closed="detail = null">
      <template v-if="detail">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="任务ID" :span="2">
            <span class="mono">{{ detail.taskId }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="任务类型">{{ detail.taskTypeName || detail.taskType }}</el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="tagOf(detail.status)" size="small" effect="light">{{ labelOf(detail.status) }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="关联知识库">{{ detail.kbId ?? '-' }}</el-descriptions-item>
          <el-descriptions-item label="创建人">{{ detail.createBy || '-' }}</el-descriptions-item>
          <el-descriptions-item label="创建时间">{{ formatDateTime(detail.createTime ?? undefined) }}</el-descriptions-item>
          <el-descriptions-item label="结束时间">
            {{ detail.endTime ? formatDateTime(detail.endTime) : '-' }}
          </el-descriptions-item>
          <el-descriptions-item label="完成/总数">
            {{ detail.processedCount ?? 0 }} / {{ detail.totalCount ?? 0 }}
          </el-descriptions-item>
          <el-descriptions-item label="失败条目">
            <span :class="{ 'text-danger': (detail.failedCount ?? 0) > 0 }">{{ detail.failedCount ?? 0 }}</span>
          </el-descriptions-item>
          <!-- 【P2-29】成功条数与子类型（向量死信批量任务有子类型：重试/归档/物理删除） -->
          <el-descriptions-item label="成功条数">
            <span class="text-success">{{ detail.successCount ?? 0 }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="任务子类型">
            {{ detail.subTypeName || '-' }}
          </el-descriptions-item>
          <el-descriptions-item label="过期清理时间" :span="2">
            {{ detail.expireTime ? formatDateTime(detail.expireTime) : '-' }}
          </el-descriptions-item>
          <!-- 【P2-27】任务类型说明：让使用者不用猜这个任务在做什么 -->
          <el-descriptions-item v-if="detail.taskTypeDescription" label="类型说明" :span="2">
            {{ detail.taskTypeDescription }}
          </el-descriptions-item>
          <!-- 【P2-28】绑定资源 + 快捷跳转（无资源绑定=全局任务，仅管理员可见） -->
          <el-descriptions-item label="绑定资源">
            <el-tag :type="detail.resourceType ? 'primary' : 'info'" size="small" effect="plain">
              {{ detail.resourceTypeName || '全局' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="资源ID">
            <span class="mono">{{ detail.resourceId ?? '-' }}</span>
            <el-button
              v-if="detail.resourceType === 'KB'"
              link
              type="primary"
              size="small"
              @click="jumpToResource(detail)"
            >
              查看知识库
            </el-button>
            <el-button
              v-else-if="detail.resourceType === 'VECTOR_DL'"
              link
              type="primary"
              size="small"
              @click="jumpToResource(detail)"
            >
              查看死信列表
            </el-button>
            <el-button
              v-else-if="detail.resourceType === 'DOC'"
              link
              type="primary"
              size="small"
              @click="jumpToResource(detail)"
            >
              查看文档
            </el-button>
          </el-descriptions-item>
        </el-descriptions>

        <div class="detail-block">
          <div class="detail-title">执行进度</div>
          <el-progress
            :percentage="detail.progressPercent ?? 0"
            :status="progressStatus(detail.status)"
            :stroke-width="14"
            text-inside
          />
        </div>

        <div v-if="detail.docIds && detail.docIds.length" class="detail-block">
          <div class="detail-title">关联文档（{{ detail.docIds.length }}）</div>
          <div class="doc-ids">
            <el-tag v-for="id in detail.docIds" :key="id" size="small" effect="plain" class="doc-id-tag">{{ id }}</el-tag>
          </div>
        </div>

        <div class="detail-block">
          <div class="detail-title">失败明细 / 错误摘要</div>
          <pre v-if="detail.errorSummary" class="error-summary">{{ detail.errorSummary }}</pre>
          <el-empty v-else description="无失败明细" :image-size="60" />
        </div>
      </template>

      <template #footer>
        <el-button :loading="detailLoading" @click="refreshDetail">刷新</el-button>
        <el-button
          v-if="canCancel && detail && detail.cancellable"
          type="danger"
          :loading="cancelling"
          @click="handleCancel(detail)"
        >
          取消任务
        </el-button>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-26】异步任务管理页面。
 *
 * 展示统一的异步任务记录（当前接入文档批量恢复 / 批量永久删除），
 * 支持按类型、状态、创建人、创建时间筛选，查看详情（进度、关联文档、失败摘要）与取消未结束任务。
 *
 * 权限：页面级 `async:task:list`（路由 meta）；取消按钮受 `async:task:cancel` 控制。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import {
  ASYNC_TASK_RESOURCE_TYPES,
  ASYNC_TASK_STATUSES,
  ASYNC_TASK_TYPES,
  cancelAsyncTask,
  getAsyncTask,
  pageAsyncTasks
} from '@/api/asyncTask'
import { useUserStore } from '@/stores/user'
import { formatDateTime } from '@/utils/format'
import type { AsyncTaskDetail, AsyncTaskItem, AsyncTaskQuery, AsyncTaskStatus } from '@/types/asyncTask'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

/** 是否可取消（权限 async:task:cancel） */
const canCancel = computed(() => userStore.hasPermission('async:task:cancel'))

const loading = ref(false)
const detailLoading = ref(false)
const cancelling = ref(false)
const rows = ref<AsyncTaskItem[]>([])
const total = ref(0)
const timeRange = ref<[string, string] | null>(null)

const detailVisible = ref(false)
const detail = ref<AsyncTaskDetail | null>(null)

const query = reactive<AsyncTaskQuery>({
  taskType: '',
  resourceType: '',
  status: '',
  createBy: '',
  startTime: undefined,
  endTime: undefined,
  current: 1,
  size: 10
})

/** 状态展示文案 */
function labelOf(status: string): string {
  return ASYNC_TASK_STATUSES.find((item) => item.value === status)?.label ?? status
}

/** 状态标签颜色 */
function tagOf(status: string): 'info' | 'primary' | 'success' | 'danger' | 'warning' {
  return ASYNC_TASK_STATUSES.find((item) => item.value === status)?.tag ?? 'info'
}

/** 进度条状态（成功/失败/取消给出对应颜色） */
function progressStatus(status: string): 'success' | 'exception' | 'warning' | undefined {
  if (status === 'SUCCESS') {
    return 'success'
  }
  if (status === 'FAILED') {
    return 'exception'
  }
  if (status === 'CANCELLED') {
    return 'warning'
  }
  return undefined
}

/** 仅未结束任务可取消 */
function isCancellable(status: AsyncTaskStatus | string): boolean {
  return status === 'PENDING' || status === 'RUNNING'
}

/** 加载任务列表 */
async function load(): Promise<void> {
  loading.value = true
  try {
    query.startTime = timeRange.value?.[0]
    query.endTime = timeRange.value?.[1]
    const page = await pageAsyncTasks({ ...query })
    rows.value = page.records
    total.value = page.total
  } finally {
    loading.value = false
  }
}

/** 查询（回到第一页） */
function handleSearch(): void {
  query.current = 1
  void load()
}

/** 重置筛选 */
function handleReset(): void {
  query.taskType = ''
  query.resourceType = ''
  query.status = ''
  query.createBy = ''
  timeRange.value = null
  query.current = 1
  void load()
}

/**
 * 翻页
 *
 * @param page 目标页码
 */
function handlePageChange(page: number): void {
  query.current = page
  void load()
}

/**
 * 调整每页条数
 *
 * @param size 每页条数
 */
function handleSizeChange(size: number): void {
  query.size = size
  query.current = 1
  void load()
}

/**
 * 查看详情
 *
 * @param row 任务行
 */
async function handleDetail(row: AsyncTaskItem): Promise<void> {
  detailVisible.value = true
  detailLoading.value = true
  try {
    detail.value = await getAsyncTask(row.taskId)
  } finally {
    detailLoading.value = false
  }
}

/** 刷新弹窗内的详情 */
async function refreshDetail(): Promise<void> {
  if (!detail.value) {
    return
  }
  detailLoading.value = true
  try {
    detail.value = await getAsyncTask(detail.value.taskId)
    await load()
    ElMessage.success('已刷新任务状态')
  } finally {
    detailLoading.value = false
  }
}

/**
 * 取消任务（二次确认）
 *
 * @param row 任务行或详情
 */
async function handleCancel(row: AsyncTaskItem): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认取消任务 ${row.taskId}？已处理的条目不会回滚，未处理的条目将不再执行。`,
      '取消确认',
      { type: 'warning', confirmButtonText: '确认取消', cancelButtonText: '返回' }
    )
  } catch {
    return
  }
  cancelling.value = true
  try {
    const updated = await cancelAsyncTask(row.taskId)
    ElMessage.success('任务已取消')
    if (detail.value && detail.value.taskId === updated.taskId) {
      detail.value = updated
    }
    await load()
  } finally {
    cancelling.value = false
  }
}

/** 【P2-27】按 taskId 直接打开详情（供告警消息页"任务详情"跳转使用） */
async function openFromQuery(): Promise<void> {
  const taskId = route.query.taskId
  if (typeof taskId === 'string' && taskId) {
    query.current = 1
    await load()
    // 列表里可能没有这条（分页/筛选），直接调详情接口也能打开
    detailVisible.value = true
    detailLoading.value = true
    try {
      detail.value = await getAsyncTask(taskId)
    } catch {
      detail.value = null
    } finally {
      detailLoading.value = false
    }
  }
}

/**
 * 【P2-28】按绑定资源跳转：知识库/向量死信 → 知识库管理；文档 → 文档管理
 * （目标页按 query 参数定位并高亮对应行）
 *
 * @param task 任务详情
 */
function jumpToResource(task: AsyncTaskDetail): void {
  if (!task.resourceId) {
    return
  }
  if (task.resourceType === 'DOC') {
    void router.push({ path: '/document', query: { docId: String(task.resourceId) } })
    return
  }
  // 【P2-29】向量死信任务：跳到向量死信列表并按 kbId 自动筛选
  if (task.resourceType === 'VECTOR_DL') {
    void router.push({ path: '/vector-dead-letter', query: { kbId: String(task.resourceId) } })
    return
  }
  void router.push({ path: '/knowledge-base', query: { kbId: String(task.resourceId) } })
}

onMounted(async () => {
  await load()
  await openFromQuery()
})
</script>

<style scoped>
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.mono {
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}

.progress-detail {
  margin-top: 2px;
  font-size: 12px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}

.detail-block {
  margin-top: 14px;
}

.detail-title {
  margin-bottom: 6px;
  font-weight: 600;
}

.doc-ids {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  max-height: 120px;
  overflow: auto;
}

.doc-id-tag {
  font-family: Consolas, Monaco, monospace;
}

.error-summary {
  margin: 0;
  max-height: 180px;
  overflow: auto;
  padding: 8px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: #fafafa;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.text-danger {
  color: var(--el-color-danger);
}
</style>
