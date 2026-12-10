<template>
  <!-- 【P2-13】文档回收站：仅管理员可见（页面权限 doc:recycle:list，见 router/index.ts） -->
  <div class="doc-recycle-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>文档回收站</span>
          <el-tag type="info" effect="plain">仅显示已删除文档</el-tag>
        </div>
      </template>

      <el-alert
        type="warning"
        :closable="false"
        show-icon
        title="关于恢复与永久删除"
        description="恢复文档会自动校正所属知识库的文档计数；若所属知识库已被删除，文档禁止恢复。永久删除只清理数据库文档元数据，MinIO 文件、Milvus 向量与 chunk 数据保留（不可撤销）。"
      />

      <el-form :model="query" inline label-width="86px" class="search-form">
        <el-form-item label="所属知识库">
          <el-select v-model="query.kbId" placeholder="全部" clearable filterable style="width: 240px">
            <el-option
              v-for="item in knowledgeBases"
              :key="item.id"
              :label="`${item.name}（ID:${item.id}）`"
              :value="item.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="文档名称">
          <el-input v-model="query.fileName" placeholder="名称关键字" clearable style="width: 180px" />
        </el-form-item>
        <el-form-item label="创建时间">
          <el-date-picker
            v-model="createRange"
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
        </el-form-item>
      </el-form>

      <div v-if="canRestore || canRemove" class="batch-bar">
        <el-button
          v-if="canRestore"
          type="primary"
          :disabled="selectedRows.length === 0"
          @click="handleBatchRestore"
        >
          批量恢复（已选 {{ selectedRows.length }} 条，单次最多 {{ BATCH_MAX }} 条）
        </el-button>
        <el-button
          v-if="canRemove"
          type="danger"
          plain
          :disabled="selectedRows.length === 0"
          @click="handleBatchRemove"
        >
          批量永久删除（已选 {{ selectedRows.length }} 条）
        </el-button>
      </div>

      <el-table
        v-loading="loading"
        :data="rows"
        row-key="id"
        border
        @selection-change="handleSelectionChange"
      >
        <el-table-column v-if="canRestore || canRemove" type="selection" width="46" />
        <el-table-column prop="fileName" label="文档名称" min-width="200" show-overflow-tooltip />
        <el-table-column label="所属知识库" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.kbName">{{ row.kbName }}</span>
            <el-tag v-else type="danger" size="small" effect="plain">知识库已删除</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="fileMd5" label="文件MD5" min-width="200" show-overflow-tooltip />
        <el-table-column prop="createTime" label="创建时间" width="170" />
        <el-table-column prop="updateTime" label="删除时间" width="170">
          <template #default="{ row }">{{ row.updateTime || '-' }}</template>
        </el-table-column>
        <el-table-column prop="deleteBy" label="删除人" width="110">
          <template #default="{ row }">{{ row.deleteBy ?? '-' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="170" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">详情</el-button>
            <el-button v-if="canRestore" link type="success" @click="handleRestore(row)">恢复</el-button>
            <el-button v-if="canRemove" link type="danger" @click="handleRemove(row)">永久删除</el-button>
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

    <!-- 详情 -->
    <el-dialog v-model="detailVisible" title="回收站文档详情" width="720px">
      <el-descriptions v-if="detail" :column="2" border>
        <el-descriptions-item label="文档ID">{{ detail.id }}</el-descriptions-item>
        <el-descriptions-item label="文档名称">{{ detail.fileName }}</el-descriptions-item>
        <el-descriptions-item label="所属知识库">
          {{ detail.kbName || `已删除（kbId=${detail.kbId}）` }}
        </el-descriptions-item>
        <el-descriptions-item label="扩展名">{{ detail.fileExt || '-' }}</el-descriptions-item>
        <el-descriptions-item label="文件大小">{{ detail.fileSize ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="文件MD5">{{ detail.fileMd5 || '-' }}</el-descriptions-item>
        <el-descriptions-item label="创建时间">{{ detail.createTime }}</el-descriptions-item>
        <el-descriptions-item label="删除时间">{{ detail.updateTime || '-' }}</el-descriptions-item>
        <el-descriptions-item label="删除人">{{ detail.deleteBy ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="可恢复">
          <el-tag :type="detail.kbDeleted ? 'danger' : 'success'" size="small" effect="light">
            {{ detail.kbDeleted ? '否（知识库已删除）' : '是' }}
          </el-tag>
        </el-descriptions-item>
      </el-descriptions>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <!-- 批量/单条任务进度 -->
    <el-dialog v-model="taskVisible" title="文档回收站批量任务结果" width="860px">
      <template v-if="task">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="任务ID">{{ task.taskId }}</el-descriptions-item>
          <el-descriptions-item label="任务类型">
            {{ task.type === 'RESTORE' ? '批量恢复' : '批量永久删除' }}
          </el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="task.status === 'RUNNING' ? 'warning' : 'success'" effect="light">
              {{ task.status === 'RUNNING' ? '执行中' : '已完成' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="成功 / 失败 / 跳过">
            <el-tag type="success" size="small" effect="plain">{{ task.success }}</el-tag>
            <el-tag type="danger" size="small" effect="plain" style="margin-left: 6px">{{ task.failed }}</el-tag>
            <el-tag type="info" size="small" effect="plain" style="margin-left: 6px">{{ task.skipped }}</el-tag>
          </el-descriptions-item>
        </el-descriptions>
        <el-progress class="progress" :percentage="taskPercent" :stroke-width="14" />
        <div class="message">{{ task.message || '执行中…' }}</div>

        <el-table :data="task.results" size="small" max-height="260" border>
          <el-table-column prop="docId" label="文档ID" min-width="150" show-overflow-tooltip />
          <el-table-column prop="fileName" label="文档名称" min-width="160" show-overflow-tooltip />
          <el-table-column label="结果" width="90" align="center">
            <template #default="{ row }">
              <el-tag :type="row.success ? 'success' : row.executed ? 'danger' : 'info'" size="small" effect="light">
                {{ row.success ? '成功' : row.executed ? '失败' : '跳过' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="message" label="说明" min-width="300" show-overflow-tooltip />
        </el-table>
      </template>
      <template #footer>
        <el-button @click="taskVisible = false">关闭</el-button>
        <el-button v-if="task && task.status === 'COMPLETED'" type="primary" @click="loadData">
          刷新列表
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-13】文档回收站页面（RuoYi-Vue 风格）
 *
 * 权限标识：
 *   - doc:recycle:list    页面与列表/详情/任务进度
 *   - doc:recycle:restore 单条/批量恢复
 *   - doc:recycle:remove  批量永久物理删除
 * 三者均只授予 ROLE_ADMIN。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import {
  batchRemoveDocuments,
  batchRestoreDocuments,
  getDocRecycleItem,
  getDocRecycleTaskStatus,
  pageDocRecycle,
  restoreDocument
} from '@/api/docRecycle'
import { listKnowledgeBases } from '@/api/knowledgebase'
import { useUserStore } from '@/stores/user'
import type { DocRecycleBatchTask, DocRecycleItem, DocRecycleQuery } from '@/types/docRecycle'
import type { KnowledgeBase } from '@/types/knowledgebase'

const BATCH_MAX = 50

const userStore = useUserStore()
const canRestore = computed(() => userStore.hasPermission('doc:recycle:restore'))
const canRemove = computed(() => userStore.hasPermission('doc:recycle:remove'))

const loading = ref(false)
const rows = ref<DocRecycleItem[]>([])
const total = ref(0)
const selectedRows = ref<DocRecycleItem[]>([])
const createRange = ref<[string, string] | null>(null)
const knowledgeBases = ref<KnowledgeBase[]>([])

const detailVisible = ref(false)
const detail = ref<DocRecycleItem | null>(null)

const taskVisible = ref(false)
const task = ref<DocRecycleBatchTask | null>(null)
let taskTimer: number | undefined

const query = reactive<DocRecycleQuery>({ kbId: null, fileName: null, current: 1, size: 10 })

const taskPercent = computed(() => {
  const current = task.value
  if (!current || !current.total) {
    return 0
  }
  return Math.min(100, Math.round((current.processed / current.total) * 100))
})

function handleSelectionChange(selection: DocRecycleItem[]) {
  selectedRows.value = selection
}

/** 加载回收站列表 */
async function loadData() {
  loading.value = true
  try {
    const page = await pageDocRecycle({
      kbId: query.kbId ?? null,
      fileName: query.fileName && query.fileName.trim() ? query.fileName.trim() : null,
      startTime: createRange.value?.[0] ?? null,
      endTime: createRange.value?.[1] ?? null,
      current: query.current,
      size: query.size
    })
    rows.value = page.records ?? []
    total.value = page.total ?? 0
    selectedRows.value = []
  } finally {
    loading.value = false
  }
}

async function loadKnowledgeBases() {
  try {
    knowledgeBases.value = (await listKnowledgeBases()) ?? []
  } catch {
    // 知识库列表失败不影响回收站展示
  }
}

function handleSearch() {
  query.current = 1
  loadData()
}

function handleReset() {
  query.kbId = null
  query.fileName = null
  createRange.value = null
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

async function openDetail(row: DocRecycleItem) {
  detail.value = row
  detailVisible.value = true
  try {
    detail.value = await getDocRecycleItem(row.id)
  } catch {
    // 详情失败保留列表数据
  }
}

/** 单条恢复 */
async function handleRestore(row: DocRecycleItem) {
  if (row.kbDeleted) {
    ElMessage.warning('所属知识库已删除，请先恢复知识库后再恢复该文档')
    return
  }
  try {
    await ElMessageBox.confirm(
      `恢复文档「${row.fileName}」后会自动校正所属知识库的文档计数（按存活文档行数对齐）。确认恢复？`,
      '恢复确认',
      { type: 'warning', confirmButtonText: '确认恢复', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    task.value = await restoreDocument(row.id)
    taskVisible.value = true
    ElMessage.success(task.value.message || '恢复完成')
    await loadData()
  } catch (error) {
    ElMessage.error((error as Error).message || '恢复失败')
  }
}

/** 批量恢复 */
async function handleBatchRestore() {
  const ids = selectedRows.value.map((row) => row.id)
  if (!checkSelection(ids)) {
    return
  }
  const deletedKbCount = selectedRows.value.filter((row) => row.kbDeleted).length
  try {
    await ElMessageBox.confirm(
      `将恢复 ${ids.length} 个文档：恢复后自动校正所属知识库计数；`
        + (deletedKbCount > 0 ? `其中 ${deletedKbCount} 个文档所属知识库已删除，将被拒绝恢复。` : '')
        + '单个失败不影响其它文档。确认执行？',
      '批量恢复确认',
      { type: 'warning', confirmButtonText: '确认恢复', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  await submitBatch(() => batchRestoreDocuments(ids))
}

/** 单条永久删除 */
async function handleRemove(row: DocRecycleItem) {
  try {
    await ElMessageBox.confirm(
      `【高危操作】将永久删除文档「${row.fileName}」的数据库元数据。\n`
        + 'MinIO 文件、Milvus 向量与 chunk 数据将保留；操作不可撤销！',
      '永久删除确认',
      { type: 'error', confirmButtonText: '我确认永久删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  await submitBatch(() => batchRemoveDocuments([row.id]))
}

/** 批量永久删除 */
async function handleBatchRemove() {
  const ids = selectedRows.value.map((row) => row.id)
  if (!checkSelection(ids)) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `【高危操作】将永久删除 ${ids.length} 个文档的数据库元数据。\n`
        + 'MinIO 文件、Milvus 向量与 chunk 数据将保留；操作不可撤销！',
      '批量永久删除确认',
      { type: 'error', confirmButtonText: '我确认永久删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  await submitBatch(() => batchRemoveDocuments(ids))
}

function checkSelection(ids: Array<string | number>): boolean {
  if (ids.length === 0) {
    ElMessage.warning('请先勾选文档')
    return false
  }
  if (ids.length > BATCH_MAX) {
    ElMessage.warning(`单次最多 ${BATCH_MAX} 条，当前已选 ${ids.length} 条`)
    return false
  }
  return true
}

async function submitBatch(action: () => Promise<DocRecycleBatchTask>) {
  try {
    task.value = await action()
    taskVisible.value = true
    ElMessage.success('批量任务已创建，正在执行')
    startTaskPolling()
  } catch (error) {
    ElMessage.error((error as Error).message || '批量操作提交失败')
  }
}

function startTaskPolling() {
  stopTaskPolling()
  taskTimer = window.setInterval(async () => {
    const taskId = task.value?.taskId
    if (!taskId) {
      stopTaskPolling()
      return
    }
    try {
      task.value = await getDocRecycleTaskStatus(taskId)
      if (task.value.status === 'COMPLETED') {
        stopTaskPolling()
        await loadData()
      }
    } catch {
      stopTaskPolling()
    }
  }, 1000)
}

function stopTaskPolling() {
  if (taskTimer) {
    window.clearInterval(taskTimer)
    taskTimer = undefined
  }
}

onMounted(() => {
  loadData()
  loadKnowledgeBases()
})

onBeforeUnmount(stopTaskPolling)
</script>

<style scoped>
.doc-recycle-view {
  padding: 16px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.search-form {
  margin-top: 14px;
}

.batch-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
}

.progress {
  margin: 12px 0 4px;
}

.message {
  color: var(--el-text-color-regular);
  font-size: 13px;
  margin-bottom: 8px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
