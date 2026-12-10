<template>
  <el-dialog
    :model-value="modelValue"
    :title="`历史版本 - ${document?.fileName ?? ''}`"
    width="1240px"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
    @open="handleOpen"
  >
    <!-- 版本列表 -->
    <template v-if="!detail">
      <div class="snapshot-toolbar">
        <span class="text-muted">
          每次文档标题 / 内容更新都会生成一个版本；快照只保存文本，不含向量。
        </span>
        <div>
          <!-- 【P2-25】勾选恰好 2 个版本时可对比（权限 doc:snapshot:list，与查看一致） -->
          <el-button
            v-if="canCompare"
            type="primary"
            size="small"
            :disabled="selectedRows.length !== 2"
            @click="handleCompare"
          >
            对比{{ compareLabel }}
          </el-button>
          <!-- 【P2-24】导出全部版本（zip：含 index.md 清单 + 每版本一个 markdown） -->
          <el-button
            v-if="canExport"
            type="primary"
            plain
            size="small"
            :icon="Download"
            :loading="exporting"
            @click="handleExportAll"
          >
            导出全部版本
          </el-button>
          <el-button :icon="Refresh" size="small" :loading="loading" @click="load">刷新</el-button>
        </div>
      </div>

      <el-table
        ref="tableRef"
        v-loading="loading"
        :data="rows"
        empty-text="暂无历史版本（文档更新后才会生成）"
        border
        row-key="id"
        @selection-change="handleSelectionChange"
      >
        <!-- 【P2-25】多选列：仅用于"选两个版本做对比" -->
        <el-table-column v-if="canCompare" type="selection" width="46" />
        <el-table-column prop="version" label="版本号" width="90" align="center">
          <template #default="{ row }">
            <el-tag type="primary" size="small" effect="plain">v{{ row.version }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作人" width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.createBy || '-' }}</template>
        </el-table-column>
        <el-table-column label="时间" width="180">
          <template #default="{ row }">{{ formatDateTime(row.createTime ?? undefined) }}</template>
        </el-table-column>
        <el-table-column label="文档标题" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.docTitle || '-' }}</template>
        </el-table-column>
        <el-table-column label="内容摘要" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="text-muted">{{ row.contentPreview || '（空正文）' }}</span>
            <div v-if="row.remark" class="snapshot-remark">备注：{{ row.remark }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="chunkCount" label="切片数" width="80" align="center" />
        <el-table-column label="操作" width="220" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="handleView(row)">详情</el-button>
            <!-- 【P2-24】导出该版本（markdown） -->
            <el-button v-if="canExport" link type="primary" size="small" @click="handleExportOne(row)">
              导出
            </el-button>
            <el-button v-if="canRestore" link type="warning" size="small" @click="handleRestore(row)">
              回滚
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, prev, pager, next"
        :total="total"
        :current-page="current"
        :page-size="size"
        @current-change="handlePageChange"
      />
    </template>

    <!-- 版本详情 -->
    <template v-else>
      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="版本号">v{{ detail.version }}</el-descriptions-item>
        <el-descriptions-item label="操作人">{{ detail.createBy || '-' }}</el-descriptions-item>
        <el-descriptions-item label="时间">{{ formatDateTime(detail.createTime ?? undefined) }}</el-descriptions-item>
        <el-descriptions-item label="切片数">{{ detail.chunkCount ?? 0 }}</el-descriptions-item>
        <el-descriptions-item label="文档标题" :span="2">{{ detail.docTitle || '-' }}</el-descriptions-item>
        <el-descriptions-item v-if="detail.remark" label="备注" :span="2">{{ detail.remark }}</el-descriptions-item>
      </el-descriptions>
      <div class="snapshot-content-title">
        <span>快照正文</span>
        <!-- 【P2-24】导出当前查看的版本 -->
        <el-button
          v-if="canExport"
          link
          type="primary"
          size="small"
          :loading="exporting"
          @click="handleExportOne(detail)"
        >
          导出此版本
        </el-button>
      </div>
      <pre class="snapshot-content">{{ detail.docContent || '（空正文）' }}</pre>
    </template>

    <template #footer>
      <el-button v-if="detail" @click="detail = null">返回列表</el-button>
      <el-button @click="emit('update:modelValue', false)">关闭</el-button>
      <el-button
        v-if="detail && canRestore"
        type="warning"
        :loading="restoring"
        @click="handleRestore(detail)"
      >
        回滚到该版本
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
/**
 * 【P2-21】文档历史版本弹窗：版本列表 → 版本详情 → 回滚。
 *
 * <p>回滚是<b>写操作</b>，二次确认在页面侧统一处理（{@code ElMessageBox.confirm}），
 * 本组件只上抛 {@code restore} 事件；这样"确认文案 + 权限判断"只有一处。</p>
 */
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Download, Refresh } from '@element-plus/icons-vue'
import type { TableInstance } from 'element-plus'
import { exportDocSnapshot, exportDocSnapshotsZip, getDocSnapshot, pageDocSnapshots } from '@/api/docSnapshot'
import { formatDateTime } from '@/utils/format'
import type { DocumentItem } from '@/types/document'
import type { DocSnapshotDetail, DocSnapshotSummary } from '@/types/docSnapshot'

const props = defineProps<{
  /** 是否显示 */
  modelValue: boolean
  /** 目标文档 */
  document: DocumentItem | null
  /** 是否可回滚（权限 doc:snapshot:restore） */
  canRestore: boolean
  /** 【P2-24】是否可导出（权限 doc:snapshot:export） */
  canExport: boolean
  /** 【P2-25】是否可对比（权限 doc:snapshot:list，与查看历史一致） */
  canCompare: boolean
  /** 是否回滚中（由页面控制） */
  restoring: boolean
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'restore', snapshot: DocSnapshotSummary | DocSnapshotDetail): void
  /** 【P2-25】请求对比两个版本（由页面打开独立 Diff 弹窗） */
  (e: 'compare', left: DocSnapshotSummary, right: DocSnapshotSummary): void
}>()

/** 表格实例（限制最多勾选 2 行时需要主动取消勾选） */
const tableRef = ref<TableInstance>()
/** 【P2-25】当前勾选的版本（只保留最近勾选的 2 条） */
const selectedRows = ref<DocSnapshotSummary[]>([])

const loading = ref(false)
/** 【P2-24】导出进行中（导出为文件下载，用按钮 loading 避免重复点击） */
const exporting = ref(false)
const rows = ref<DocSnapshotSummary[]>([])
const total = ref(0)
const current = ref(1)
const size = 10
const detail = ref<DocSnapshotDetail | null>(null)

/** 打开时加载第一页，并清掉上一次的勾选（换文档/重开不应带着旧选择） */
function handleOpen(): void {
  detail.value = null
  current.value = 1
  selectedRows.value = []
  tableRef.value?.clearSelection()
  void load()
}

watch(
  () => props.modelValue,
  (visible) => {
    if (visible) {
      handleOpen()
    }
  }
)

/** 加载当前页版本列表 */
async function load(): Promise<void> {
  const docId = props.document?.id
  if (!docId) {
    rows.value = []
    total.value = 0
    return
  }
  loading.value = true
  try {
    const page = await pageDocSnapshots(docId, current.value, size)
    rows.value = page.records ?? []
    total.value = page.total ?? 0
  } finally {
    loading.value = false
  }
}

/**
 * 查看某版本详情
 *
 * @param row 列表项
 */
async function handleView(row: DocSnapshotSummary): Promise<void> {
  detail.value = await getDocSnapshot(row.id)
}

/**
 * 翻页
 *
 * @param page 页码
 */
function handlePageChange(page: number): void {
  current.value = page
  void load()
}

/**
 * 【P2-25】勾选变化：最多保留 2 条
 *
 * Element Plus 的表格多选没有内置上限，这里在"第 3 次勾选"时主动把多出来的那条取消勾选，
 * 保持"只勾 2 条才能对比"的语义（比弹提示更顺手）。
 *
 * @param rows 当前勾选行
 */
function handleSelectionChange(rows: DocSnapshotSummary[]): void {
  if (rows.length > 2) {
    const overflow = rows.filter((row) => !selectedRows.value.some((item) => item.id === row.id))
    overflow.forEach((row) => tableRef.value?.toggleRowSelection(row, false))
    selectedRows.value = rows.filter((row) => !overflow.some((item) => item.id === row.id))
    ElMessage.info('最多只能勾选 2 个版本进行对比')
    return
  }
  selectedRows.value = [...rows]
}

/**
 * 勾选的两个版本按"旧 → 新"归一化
 *
 * 归一化后再展示与对比，避免"先点新版本"时提示与实际 diff 方向不一致。
 *
 * @returns [左(旧), 右(新)] 或 null
 */
const comparePair = computed<[DocSnapshotSummary, DocSnapshotSummary] | null>(() => {
  if (selectedRows.value.length !== 2) {
    return null
  }
  const [first, second] = selectedRows.value
  return first.version <= second.version ? [first, second] : [second, first]
})

/** 对比按钮文案（未选中 2 条时只显示"对比"） */
const compareLabel = computed(() => {
  const pair = comparePair.value
  return pair ? `（v${pair[0].version} ↔ v${pair[1].version}）` : ''
})

/**
 * 【P2-25】请求对比：把两个版本按"旧 → 新"排序后交给页面打开 Diff 弹窗
 */
function handleCompare(): void {
  const pair = comparePair.value
  if (!pair) {
    return
  }
  emit('compare', pair[0], pair[1])
}

/**
 * 上抛回滚请求
 *
 * @param snapshot 目标版本
 */
function handleRestore(snapshot: DocSnapshotSummary | DocSnapshotDetail): void {
  emit('restore', snapshot)
}

/**
 * 【P2-24】导出单个版本（markdown）
 *
 * 导出是纯只读下载，不改变页面状态，因此直接在组件内完成（不再上抛给页面）。
 *
 * @param snapshot 目标版本
 */
async function handleExportOne(snapshot: DocSnapshotSummary | DocSnapshotDetail): Promise<void> {
  exporting.value = true
  try {
    await exportDocSnapshot(snapshot.id)
    ElMessage.success(`已导出 v${snapshot.version} 的 markdown 文件`)
  } finally {
    exporting.value = false
  }
}

/**
 * 【P2-24】导出全部版本（zip 打包，二次确认）
 */
async function handleExportAll(): Promise<void> {
  const target = props.document
  if (!target) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `将把《${target.fileName}》的全部历史版本打包为 zip 下载（含 index.md 清单与每版本一个 markdown）。`
        + '导出为只读操作，不会修改快照、文档、向量与原始文件。确认导出？',
      '导出确认',
      { type: 'info', confirmButtonText: '确认导出', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  exporting.value = true
  try {
    await exportDocSnapshotsZip(target.id)
    ElMessage.success('已开始下载全部版本压缩包')
  } finally {
    exporting.value = false
  }
}

defineExpose({ load })
</script>

<style scoped>
.snapshot-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}

.snapshot-remark {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.snapshot-content-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 12px 0 6px;
  font-weight: 600;
}

.snapshot-content {
  max-height: 320px;
  overflow: auto;
  margin: 0;
  padding: 10px 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-lighter);
  font-size: 12px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
