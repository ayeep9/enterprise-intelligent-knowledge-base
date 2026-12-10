<template>
  <!-- 【P2-16】解析死信列表：仅管理员可见（页面权限 parse:dl:list，见 router/index.ts） -->
  <div class="parse-dl-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>解析死信管理</span>
          <el-tag type="danger" effect="plain">超过最大重试次数，需人工介入</el-tag>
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
        <el-table-column prop="id" label="死信ID" width="200" show-overflow-tooltip />
        <el-table-column label="文档名称" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.docName || `文档#${row.docId}` }}</template>
        </el-table-column>
        <el-table-column label="知识库" width="160" show-overflow-tooltip>
          <template #default="{ row }">{{ row.kbName || (row.kbId ? `知识库#${row.kbId}` : '-') }}</template>
        </el-table-column>
        <el-table-column label="重试次数" width="110" align="center">
          <template #default="{ row }">{{ row.retryCount ?? 0 }} / {{ row.maxRetry ?? '-' }}</template>
        </el-table-column>
        <el-table-column prop="errorMsg" label="失败原因" min-width="260" show-overflow-tooltip />
        <el-table-column prop="createTime" label="创建时间" width="180" />
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">详情</el-button>
            <el-button v-if="canRetry" link type="warning" @click="handleRetry(row)">手动重试</el-button>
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

    <el-dialog v-model="detailVisible" title="解析死信详情" width="860px">
      <el-descriptions v-if="detail" :column="2" border>
        <el-descriptions-item label="死信ID">{{ detail.id }}</el-descriptions-item>
        <el-descriptions-item label="原任务ID">{{ detail.taskId ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="文档ID">{{ detail.docId }}</el-descriptions-item>
        <el-descriptions-item label="文档名称">{{ detail.docName || '-' }}</el-descriptions-item>
        <el-descriptions-item label="知识库">{{ detail.kbName || detail.kbId || '-' }}</el-descriptions-item>
        <el-descriptions-item label="重试次数">
          {{ detail.retryCount ?? 0 }} / {{ detail.maxRetry ?? '-' }}
        </el-descriptions-item>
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
 * 【P2-16】解析死信管理页面（RuoYi-Vue 风格）
 *
 * 权限标识：`parse:dl:list`（页面/查询/详情）、`parse:dl:retry`（手动重试），仅 ROLE_ADMIN。
 *
 * 与任务列表同样不做自动轮询：死信是"需要人来看一眼"的异常堆积，
 * 手动刷新比后台定时请求更符合运维习惯，也不会给数据库增加无谓压力。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, RefreshRight, Search } from '@element-plus/icons-vue'
import { getParseDeadLetter, pageParseDeadLetters, retryParseDeadLetter } from '@/api/parseTask'
import { listKnowledgeBases } from '@/api/knowledgebase'
import { useUserStore } from '@/stores/user'
import type { KnowledgeBase } from '@/types/knowledgebase'
import type { ParseDlItem } from '@/types/parseTask'

const userStore = useUserStore()
/** 按钮级权限：无 parse:dl:retry 时整个"手动重试"按钮隐藏 */
const canRetry = computed(() => userStore.hasPermission('parse:dl:retry'))

const loading = ref(false)
const rows = ref<ParseDlItem[]>([])
const total = ref(0)
const knowledgeBases = ref<KnowledgeBase[]>([])
const timeRange = ref<[string, string] | null>(null)

const detailVisible = ref(false)
const detail = ref<ParseDlItem | null>(null)

const query = reactive<{
  kbId: string | number | null
  docId: string
  current: number
  size: number
}>({ kbId: null, docId: '', current: 1, size: 10 })

/**
 * 文档ID只接受数字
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
    const page = await pageParseDeadLetters({
      kbId: query.kbId ?? null,
      docId: normalizedDocId(),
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

async function openDetail(row: ParseDlItem) {
  detail.value = row
  detailVisible.value = true
  try {
    detail.value = await getParseDeadLetter(row.id)
  } catch {
    // 详情失败时保留列表数据
  }
}

/** 手动重试死信：二次确认 → 删除死信记录并复活任务 → 刷新列表 */
async function handleRetry(row: ParseDlItem) {
  const docLabel = row.docName || `文档#${row.docId}`
  try {
    await ElMessageBox.confirm(
      `将删除该死信记录并把「${docLabel}」的解析任务复活为排队（重试次数清零）后重新入队，确认继续？`,
      '死信重试确认',
      { type: 'warning', confirmButtonText: '确认重试', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await retryParseDeadLetter(row.id)
    ElMessage.success('死信已复活并重新入队')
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
    // 知识库下拉失败不影响死信查询
  }
})
</script>

<style scoped>
.parse-dl-view {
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
