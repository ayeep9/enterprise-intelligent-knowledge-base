<template>
  <div>
    <PageHeader title="文档管理" description="文档上传、解析状态进度与切片情况">
      <template #actions>
        <el-button :loading="loading" @click="load">
          <el-icon><Refresh /></el-icon>
          <span>刷新</span>
        </el-button>
        <el-button v-if="can('doc:upload')" type="primary" @click="uploadVisible = true">
          <el-icon><Upload /></el-icon>
          <span>上传文档</span>
        </el-button>
      </template>
    </PageHeader>

    <el-card class="card-gap" shadow="never">
      <el-form :inline="true" @submit.prevent="handleSearch">
        <el-form-item label="知识库">
          <el-select
            v-model="query.kbId"
            placeholder="全部可见知识库"
            clearable
            style="width: 200px"
            @change="handleSearch"
          >
            <el-option v-for="kb in kbList" :key="kb.id" :label="kb.name" :value="kb.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="文件名">
          <el-input
            v-model="query.keyword"
            placeholder="按文件名模糊查询"
            clearable
            style="width: 200px"
            @keyup.enter="handleSearch"
          />
        </el-form-item>
        <el-form-item label="解析状态">
          <el-select v-model="query.status" placeholder="全部" clearable style="width: 140px">
            <el-option label="待解析" :value="DOC_STATUS.PENDING" />
            <el-option label="解析中" :value="DOC_STATUS.PARSING" />
            <el-option label="解析成功" :value="DOC_STATUS.SUCCESS" />
            <el-option label="解析失败" :value="DOC_STATUS.FAILED" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="handleSearch">查询</el-button>
          <el-button @click="handleReset">重置</el-button>
        </el-form-item>
      </el-form>

      <div class="poll-tip text-muted">
        <el-switch v-model="autoRefresh" size="small" active-text="自动刷新解析进度（每 2 秒）" />
        <span v-if="parsingCount > 0">当前有 {{ parsingCount }} 个文档正在解析…</span>
      </div>
    </el-card>

    <!-- 【P2-28】由异步任务详情跳转而来时提示定位的文档（列表接口无 docId 过滤，故用于人工核对） -->
    <el-alert
      v-if="locatedDocId"
      class="locate-alert"
      type="info"
      :closable="true"
      show-icon
      :title="`已按异步任务的绑定资源定位文档：${locatedDocId}`"
      @close="clearLocate"
    />

    <el-card shadow="never">
      <DocumentTable
        :documents="list"
        :loading="loading"
        :can-parse="can('doc:parse')"
        :can-delete="can('doc:delete')"
        :can-update="can('doc:update')"
        :can-snapshot="can('doc:snapshot:list')"
        @parse="handleParse"
        @reset="handleResetParse"
        @vectorize="handleVectorize"
        @download="handleDownload"
        @remove="handleRemove"
        @edit="handleEdit"
        @history="handleHistory"
      />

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

    <DocumentUploadDialog v-model="uploadVisible" :default-kb-id="query.kbId ?? null" @uploaded="handleUploaded" />

    <!-- 【P2-21】编辑文档（标题/内容）：保存成功后自动生成历史版本快照 -->
    <DocumentEditDialog
      v-model="editVisible"
      :document="editingDocument"
      :submitting="editSubmitting"
      @submit="handleEditSubmit"
    />

    <!-- 【P2-21/P2-24/P2-25】历史版本：列表 / 详情 / 回滚 / 导出 / 两版本对比 -->
    <DocumentSnapshotDialog
      ref="snapshotDialogRef"
      v-model="snapshotVisible"
      :document="snapshotDocument"
      :can-restore="can('doc:snapshot:restore')"
      :can-export="can('doc:snapshot:export')"
      :can-compare="can('doc:snapshot:list')"
      :restoring="snapshotRestoring"
      @restore="handleRestore"
      @compare="handleCompare"
    />

    <!-- 【P2-25】Diff 预览弹窗（独立弹窗，叠加在版本列表之上） -->
    <SnapshotCompareDialog
      v-model="compareVisible"
      :doc-id="snapshotDocument?.id ?? null"
      :left="compareLeft"
      :right="compareRight"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deleteDocument, downloadDocument, getParseStatus, pageDocuments, parseDocument, resetDocumentParse, updateDocument, vectorizeDocument } from '@/api/document'
import { restoreDocSnapshot } from '@/api/docSnapshot'
import { listKnowledgeBases } from '@/api/knowledgebase'
import { useUserStore } from '@/stores/user'
import { DOC_STATUS, type DocumentItem, type DocumentQuery } from '@/types/document'
import type { DocSnapshotDetail, DocSnapshotSummary, DocumentUpdatePayload } from '@/types/docSnapshot'
import type { KnowledgeBase } from '@/types/knowledgebase'
import PageHeader from '@/components/base/PageHeader.vue'
import DocumentTable from '@/components/business/document/DocumentTable.vue'
import DocumentEditDialog from '@/components/business/document/DocumentEditDialog.vue'
import DocumentSnapshotDialog from '@/components/business/document/DocumentSnapshotDialog.vue'
import SnapshotCompareDialog from '@/components/business/document/SnapshotCompareDialog.vue'
import DocumentUploadDialog from '@/components/business/document/DocumentUploadDialog.vue'

/**
 * 文档管理页
 *
 * 解析是后端异步任务，因此这里做两件事：
 *   ① 列表展示解析状态与切片数；
 *   ② 对处于"解析中"的文档按 2 秒轮询解析状态接口，状态变为成功/失败后停止并提示。
 * 轮询请求带 silent，避免网络抖动时反复弹窗。
 */
const userStore = useUserStore()
const route = useRoute()
const router = useRouter()

/**
 * 【P2-28】从"异步任务详情"跳转过来时带的定位文档ID
 *
 * 文档列表接口按 kbId/关键字筛选（没有 docId 过滤），因此这里定位用于提示与人工核对，
 * 不改变原列表查询语义。
 */
const locatedDocId = computed(() => {
  const value = route.query.docId
  return typeof value === 'string' && value ? value : ''
})

/** 清除定位参数 */
function clearLocate(): void {
  const query = { ...route.query }
  delete query.docId
  void router.replace({ path: route.path, query })
}

const loading = ref(false)
const list = ref<DocumentItem[]>([])
const total = ref(0)
const kbList = ref<KnowledgeBase[]>([])
const uploadVisible = ref(false)
const autoRefresh = ref(true)

const query = reactive<DocumentQuery>({
  current: 1,
  size: 10,
  kbId: undefined,
  keyword: undefined,
  status: undefined
})

const parsingCount = computed(() => list.value.filter((item) => item.status === DOC_STATUS.PARSING).length)

/**
 * 权限判断
 *
 * @param code 权限码
 * @returns 是否拥有
 */
function can(code: string): boolean {
  return userStore.hasPermission(code)
}

// ---------------------------------------------------------------- 列表

/** 加载文档分页 */
async function load(): Promise<void> {
  loading.value = true
  try {
    const page = await pageDocuments({ ...query })
    list.value = page.records
    total.value = page.total
    syncPolling()
  } finally {
    loading.value = false
  }
}

/** 加载知识库下拉 */
async function loadKbList(): Promise<void> {
  kbList.value = await listKnowledgeBases()
}

/** 点击查询（回到第一页） */
function handleSearch(): void {
  query.current = 1
  void load()
}

/** 重置筛选条件 */
function handleReset(): void {
  query.kbId = undefined
  query.keyword = undefined
  query.status = undefined
  query.current = 1
  void load()
}

/**
 * 翻页
 *
 * @param page 新页码
 */
function handlePageChange(page: number): void {
  query.current = page
  void load()
}

/**
 * 改变每页条数
 *
 * @param size 每页条数
 */
function handleSizeChange(size: number): void {
  query.size = size
  query.current = 1
  void load()
}

// ---------------------------------------------------------------- 解析进度轮询

let timer: number | undefined

/** 停止轮询 */
function stopPolling(): void {
  if (timer !== undefined) {
    window.clearInterval(timer)
    timer = undefined
  }
}

/** 有"解析中"的文档且开启了自动刷新时才轮询 */
function syncPolling(): void {
  if (!autoRefresh.value || parsingCount.value === 0) {
    stopPolling()
    return
  }
  if (timer !== undefined) {
    return
  }
  timer = window.setInterval(() => {
    void pollParseStatus()
  }, 2000)
}

/** 轮询解析状态并就地更新行数据 */
async function pollParseStatus(): Promise<void> {
  const parsing = list.value.filter((item) => item.status === DOC_STATUS.PARSING)
  if (parsing.length === 0) {
    stopPolling()
    return
  }
  await Promise.all(
    parsing.map(async (item) => {
      const status = await getParseStatus(item.id)
      const target = list.value.find((row) => row.id === item.id)
      if (!target) {
        return
      }
      target.status = status.status
      target.statusDesc = status.statusDesc
      target.chunkCount = status.chunkCount
      target.errorMsg = status.errorMsg
      if (status.status === DOC_STATUS.SUCCESS) {
        ElMessage.success(`《${status.fileName}》解析完成，切片 ${status.chunkCount} 个`)
      } else if (status.status === DOC_STATUS.FAILED) {
        ElMessage.error(`《${status.fileName}》解析失败：${status.errorMsg ?? '未知原因'}`)
      } else if (status.status === DOC_STATUS.DEAD) {
        // 死信：重试预算已耗尽，提示用户走「重置重试」而不是继续点「解析」
        ElMessage.error(`《${status.fileName}》多次解析失败已暂停重试，请使用「重置重试」后重新解析`)
      }
    })
  )
  if (parsingCount.value === 0) {
    stopPolling()
  }
}

watch(autoRefresh, () => syncPolling())

// ---------------------------------------------------------------- 行操作

/**
 * 触发解析
 *
 * @param row 文档行
 */
async function handleParse(row: DocumentItem): Promise<void> {
  await parseDocument(row.id)
  ElMessage.success(`《${row.fileName}》已提交解析`)
  row.status = DOC_STATUS.PARSING
  row.statusDesc = '解析中'
  syncPolling()
}

/**
 * 人工重置重试
 *
 * 场景：解析失败、进入死信（重试预算耗尽）、或进程崩溃后长时间卡在「解析中」。
 * 重置会把状态置回「待解析」并清空重试预算，用户随后可再次点击「解析」。
 *
 * @param row 文档行
 */
async function handleResetParse(row: DocumentItem): Promise<void> {
  const stuck = row.status === DOC_STATUS.PARSING
  try {
    await ElMessageBox.confirm(
      stuck
        ? `《${row.fileName}》当前显示「解析中」。若确认该任务已随进程崩溃而中断，可强制重置其状态；` +
          `仍在正常运行的任务请勿重置。是否继续？`
        : `确认重置《${row.fileName}》的解析状态？重置后可重新提交解析。`,
      '重置重试',
      { type: 'warning', confirmButtonText: '确认重置' }
    )
  } catch {
    return
  }
  // 卡在「解析中」的行只有强制重置才能通过后端边界校验（未超时的在途任务会被拒绝）
  await resetDocumentParse(row.id, stuck)
  ElMessage.success(`《${row.fileName}》解析状态已重置，可重新解析`)
  await load()
}

/**
 * 触发向量化
 *
 * 说明：向量化是阶段5 已交付的接口。放在这里是为了打通
 * "上传 → 解析 → 可被检索/问答引用"的闭环，而不是新造能力。
 *
 * @param row 文档行
 */
async function handleVectorize(row: DocumentItem): Promise<void> {
  const result = await vectorizeDocument(row.id)
  ElMessage.success(`已提交向量化：受理 ${result.accepted} 个切片，跳过 ${result.skipped} 个`)
}

/**
 * [改动] 下载文档：改为走后端代理下载接口，不再直连 MinIO 预签名地址
 *
 * 原因：预签名地址的 Host 是后端配置的对象存储端点，容器化部署下为内部域名
 * （`http://minio:9000`），宿主机浏览器解析不了 → 点击下载必然失败。
 * 现在由后端读流回传（`GET /api/documents/{id}/download`），浏览器只与后端同源交互，
 * 权限校验也仍然由后端负责。
 *
 * @param row 文档行
 */
async function handleDownload(row: DocumentItem): Promise<void> {
  await downloadDocument(row.id, row.fileName)
}

/**
 * 删除文档
 *
 * @param row 文档行
 */
async function handleRemove(row: DocumentItem): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认删除《${row.fileName}》？其切片与向量会一并清理。`,
      '危险操作',
      { type: 'warning', confirmButtonText: '确认删除' }
    )
  } catch {
    return
  }
  await deleteDocument(row.id)
  ElMessage.success('文档已删除')
  await load()
}

/** 上传完成后刷新列表并开始轮询 */
async function handleUploaded(): Promise<void> {
  query.current = 1
  await load()
}

// ------------------------------------------------- 【P2-21】编辑与历史版本

const editVisible = ref(false)
const editSubmitting = ref(false)
const editingDocument = ref<DocumentItem | null>(null)

const snapshotVisible = ref(false)
const snapshotRestoring = ref(false)
const snapshotDocument = ref<DocumentItem | null>(null)
const snapshotDialogRef = ref<InstanceType<typeof DocumentSnapshotDialog> | null>(null)

// ------------------------------------------------- 【P2-25】版本对比

/** 对比弹窗是否可见 */
const compareVisible = ref(false)
/** 对比的左版本（旧） */
const compareLeft = ref<DocSnapshotSummary | null>(null)
/** 对比的右版本（新） */
const compareRight = ref<DocSnapshotSummary | null>(null)

/**
 * 打开 Diff 预览弹窗（由版本列表勾选 2 条后触发）
 *
 * @param left  左版本（旧）
 * @param right 右版本（新）
 */
function handleCompare(left: DocSnapshotSummary, right: DocSnapshotSummary): void {
  compareLeft.value = left
  compareRight.value = right
  compareVisible.value = true
}

/**
 * 打开编辑弹窗
 *
 * @param row 文档行
 */
function handleEdit(row: DocumentItem): void {
  editingDocument.value = row
  editVisible.value = true
}

/**
 * 提交文档更新（标题/内容），成功后历史版本里会多出一条快照
 *
 * @param payload 更新内容
 */
async function handleEditSubmit(payload: DocumentUpdatePayload): Promise<void> {
  const target = editingDocument.value
  if (!target) {
    return
  }
  editSubmitting.value = true
  try {
    await updateDocument(target.id, payload)
    ElMessage.success('文档已更新，并已生成历史版本快照')
    editVisible.value = false
    await load()
  } finally {
    editSubmitting.value = false
  }
}

/**
 * 打开历史版本弹窗
 *
 * @param row 文档行
 */
function handleHistory(row: DocumentItem): void {
  snapshotDocument.value = row
  snapshotVisible.value = true
}

/**
 * 回滚到指定历史版本（二次确认）
 *
 * @param snapshot 目标版本
 */
async function handleRestore(snapshot: DocSnapshotSummary | DocSnapshotDetail): Promise<void> {
  const target = snapshotDocument.value
  if (!target) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `确认把《${target.fileName}》回滚到 v${snapshot.version}？`
        + '回滚只恢复标题与正文（向量库不会回滚），并会生成一条新的历史版本。',
      '回滚确认',
      { type: 'warning', confirmButtonText: '确认回滚', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  snapshotRestoring.value = true
  try {
    const result = await restoreDocSnapshot(snapshot.id)
    ElMessage.success(result.message || '回滚完成')
    await load()
    await snapshotDialogRef.value?.load()
  } finally {
    snapshotRestoring.value = false
  }
}

onMounted(async () => {
  await loadKbList()
  await load()
})

onBeforeUnmount(stopPolling)
</script>

<style scoped>
.poll-tip {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.locate-alert {
  margin-bottom: 12px;
}

</style>
