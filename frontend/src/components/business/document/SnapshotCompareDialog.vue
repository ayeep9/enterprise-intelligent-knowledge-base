<template>
  <el-dialog
    :model-value="modelValue"
    title="版本对比（Diff）"
    width="1240px"
    top="6vh"
    append-to-body
    :close-on-click-modal="false"
    @update:model-value="handleVisibleChange"
    @closed="handleClosed"
  >
    <div v-loading="loading" class="compare-body">
      <!-- 左右版本元信息：分栏展示 -->
      <div class="side-row">
        <el-card shadow="never" class="side-card">
          <template #header>
            <div class="side-header">
              <el-tag type="info" size="small" effect="plain">左版本（旧）</el-tag>
              <span class="side-version">v{{ leftSide?.version ?? left?.version ?? '-' }}</span>
            </div>
          </template>
          <el-descriptions :column="1" size="small" border>
            <el-descriptions-item label="快照ID">{{ leftSide?.snapshotId ?? left?.id ?? '-' }}</el-descriptions-item>
            <el-descriptions-item label="文档标题">{{ leftSide?.docTitle || '-' }}</el-descriptions-item>
            <el-descriptions-item label="操作人">{{ leftSide?.createBy || '-' }}</el-descriptions-item>
            <el-descriptions-item label="时间">{{ formatDateTime(leftSide?.createTime ?? undefined) }}</el-descriptions-item>
            <el-descriptions-item label="切片数">{{ leftSide?.chunkCount ?? 0 }}</el-descriptions-item>
            <el-descriptions-item label="备注">{{ leftSide?.remark || '-' }}</el-descriptions-item>
            <el-descriptions-item label="字符数">
              {{ leftSide?.charCount ?? 0 }}
              <span v-if="leftSide?.truncated" class="text-muted">/ {{ leftSide?.originalCharCount }}（已截断）</span>
            </el-descriptions-item>
          </el-descriptions>
        </el-card>

        <el-card shadow="never" class="side-card">
          <template #header>
            <div class="side-header">
              <el-tag type="primary" size="small" effect="plain">右版本（新）</el-tag>
              <span class="side-version">v{{ rightSide?.version ?? right?.version ?? '-' }}</span>
            </div>
          </template>
          <el-descriptions :column="1" size="small" border>
            <el-descriptions-item label="快照ID">{{ rightSide?.snapshotId ?? right?.id ?? '-' }}</el-descriptions-item>
            <el-descriptions-item label="文档标题">{{ rightSide?.docTitle || '-' }}</el-descriptions-item>
            <el-descriptions-item label="操作人">{{ rightSide?.createBy || '-' }}</el-descriptions-item>
            <el-descriptions-item label="时间">{{ formatDateTime(rightSide?.createTime ?? undefined) }}</el-descriptions-item>
            <el-descriptions-item label="切片数">{{ rightSide?.chunkCount ?? 0 }}</el-descriptions-item>
            <el-descriptions-item label="备注">{{ rightSide?.remark || '-' }}</el-descriptions-item>
            <el-descriptions-item label="字符数">
              {{ rightSide?.charCount ?? 0 }}
              <span v-if="rightSide?.truncated" class="text-muted">/ {{ rightSide?.originalCharCount }}（已截断）</span>
            </el-descriptions-item>
          </el-descriptions>
        </el-card>
      </div>

      <!-- 统计与图例 -->
      <div class="diff-toolbar">
        <div class="legend">
          <span class="legend-item"><i class="dot dot-added" />新增 {{ result?.addedCount ?? 0 }} 段</span>
          <span class="legend-item"><i class="dot dot-removed" />删除 {{ result?.removedCount ?? 0 }} 段</span>
          <span class="legend-item"><i class="dot dot-unchanged" />未变更 {{ result?.unchangedCount ?? 0 }} 段</span>
        </div>
        <span class="text-muted">共 {{ result?.totalChars ?? 0 }} 字符参与对比</span>
      </div>

      <!-- 截断提示 -->
      <el-alert
        v-if="result?.truncated"
        class="truncate-alert"
        type="warning"
        :closable="false"
        show-icon
        :title="result.message || '内容已截断，请使用导出查看完整版本'"
      />

      <!-- 差异内容：带样式标记，超长时弹窗内滚动 -->
      <div v-if="!loading && result" class="diff-body">
        <template v-if="result.segments.length">
          <div
            v-for="(segment, index) in result.segments"
            :key="index"
            class="diff-segment"
            :class="'diff-' + segment.type"
          >
            <span class="diff-marker">{{ markerOf(segment.type) }}</span>
            <pre class="diff-text">{{ segment.text }}</pre>
          </div>
        </template>
        <el-empty v-else description="两个版本没有可对比的正文（可能都是空正文）" :image-size="80" />
      </div>

      <!-- 空状态 / 失败重试 -->
      <el-empty v-if="!loading && !result && !errorMessage" description="暂无对比数据" :image-size="80" />
      <el-alert
        v-if="errorMessage"
        class="truncate-alert"
        type="error"
        :closable="false"
        show-icon
        :title="errorMessage"
      />
    </div>

    <template #footer>
      <el-button :loading="loading" @click="load">重新对比</el-button>
      <el-button @click="emit('update:modelValue', false)">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
/**
 * 【P2-25】快照版本对比（Diff 预览）弹窗。
 *
 * 展示方式说明：需求要求"左右分栏展示版本元信息，中间展示带样式标记的差异内容"。
 * 这里实现为 **上方左右两张元信息卡（左旧/右新）+ 下方统一 diff 视图**：
 * 元信息按左右分栏对照，正文差异用统一视图（added/removed/unchanged 三种底色 + 行首标记）——
 * 统一视图比"左右双栏正文"更适合段落级改动（中文段落较长，双栏会让每行都被挤断）。
 */
import { ref, watch } from 'vue'
import { formatDateTime } from '@/utils/format'
import { compareDocSnapshots } from '@/api/docSnapshot'
import type { DiffSegmentType, DocSnapshotCompareResult, DocSnapshotSummary } from '@/types/docSnapshot'
import type { SnowflakeId } from '@/types/api'

const props = defineProps<{
  /** 是否显示 */
  modelValue: boolean
  /** 文档ID */
  docId: SnowflakeId | null
  /** 左版本（旧） */
  left: DocSnapshotSummary | null
  /** 右版本（新） */
  right: DocSnapshotSummary | null
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
}>()

const loading = ref(false)
const result = ref<DocSnapshotCompareResult | null>(null)
const errorMessage = ref('')

/** 左/右元信息（接口返回优先，未加载完时回落到列表行数据） */
const leftSide = ref<DocSnapshotCompareResult['left'] | null>(null)
const rightSide = ref<DocSnapshotCompareResult['right'] | null>(null)

/** 打开时自动加载对比结果 */
watch(
  () => [props.modelValue, props.left?.id, props.right?.id],
  () => {
    if (props.modelValue) {
      load()
    }
  },
  { immediate: true }
)

/** 拉取对比结果 */
async function load(): Promise<void> {
  const targetDocId = props.docId
  const leftId = props.left?.id
  const rightId = props.right?.id
  if (!targetDocId || !leftId || !rightId) {
    result.value = null
    errorMessage.value = '缺少对比所需的版本信息'
    return
  }
  loading.value = true
  errorMessage.value = ''
  try {
    const data = await compareDocSnapshots(targetDocId, leftId, rightId)
    result.value = data
    leftSide.value = data.left
    rightSide.value = data.right
  } catch (error) {
    // 请求层已统一提示；这里保留错误文案便于在弹窗内给出可读的失败态（不阻断关闭）
    result.value = null
    leftSide.value = null
    rightSide.value = null
    errorMessage.value = error instanceof Error ? error.message : '对比失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

/**
 * 差异段落的行首标记
 *
 * @param type 标记类型
 * @returns 标记字符
 */
function markerOf(type: DiffSegmentType): string {
  if (type === 'added') {
    return '+'
  }
  if (type === 'removed') {
    return '-'
  }
  return ' '
}

/**
 * 关闭时清空结果，避免下次打开闪出上一次内容
 *
 * @param value 新的显示状态
 */
function handleVisibleChange(value: boolean): void {
  emit('update:modelValue', value)
}

/** 弹窗关闭动画结束后重置内部状态 */
function handleClosed(): void {
  result.value = null
  leftSide.value = null
  rightSide.value = null
  errorMessage.value = ''
}
</script>

<style scoped>
.compare-body {
  min-height: 260px;
}

.side-row {
  display: flex;
  gap: 12px;
}

.side-card {
  flex: 1;
  min-width: 0;
}

.side-header {
  display: flex;
  align-items: center;
  gap: 8px;
}

.side-version {
  font-weight: 600;
}

.diff-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 12px 0 8px;
  font-size: 12px;
}

.legend {
  display: flex;
  gap: 16px;
}

.legend-item {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.dot {
  display: inline-block;
  width: 10px;
  height: 10px;
  border-radius: 2px;
}

.dot-added {
  background: #e7f7ed;
  border: 1px solid #67c23a;
}

.dot-removed {
  background: #fdecec;
  border: 1px solid #f56c6c;
}

.dot-unchanged {
  background: #f5f7fa;
  border: 1px solid #dcdfe6;
}

.truncate-alert {
  margin-bottom: 8px;
}

.diff-body {
  max-height: 46vh;
  overflow: auto;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  padding: 8px 10px;
  background: #fff;
}

.diff-segment {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  padding: 2px 4px;
  border-radius: 3px;
  margin-bottom: 2px;
}

.diff-added {
  background: #e7f7ed;
}

.diff-removed {
  background: #fdecec;
}

.diff-unchanged {
  background: transparent;
}

.diff-marker {
  flex: none;
  width: 10px;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.7;
  color: #909399;
  user-select: none;
}

.diff-text {
  margin: 0;
  flex: 1;
  min-width: 0;
  font-family: Consolas, Monaco, 'Courier New', monospace;
  font-size: 12px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-all;
}

.diff-added .diff-text {
  color: #1f7a3d;
}

.diff-removed .diff-text {
  color: #b8352f;
  text-decoration: line-through;
}
</style>
