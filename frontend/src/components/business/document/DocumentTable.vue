<template>
  <el-table v-loading="loading" :data="documents" empty-text="暂无文档">
    <el-table-column label="文件名" min-width="240">
      <template #default="{ row }">
        <div class="doc-name">{{ row.fileName }}</div>
        <div class="doc-meta text-muted">
          {{ row.fileExt || '-' }} · {{ formatFileSize(row.fileSize) }}
        </div>
      </template>
    </el-table-column>

    <el-table-column label="解析状态" width="200">
      <template #default="{ row }">
        <StatusTag :text="row.statusDesc" :type="docStatusTagType(row.status)" />
        <!-- 解析中显示不确定进度条：后端只给出"解析中/成功/失败"，没有百分比，
             用确定进度会凭空造出一个假的进度值 -->
        <el-progress
          v-if="row.status === DOC_STATUS.PARSING"
          class="parse-progress"
          :percentage="100"
          :indeterminate="true"
          :duration="2"
          :show-text="false"
          :stroke-width="6"
        />
        <div v-if="(row.status === DOC_STATUS.FAILED || row.status === DOC_STATUS.DEAD) && row.errorMsg" class="doc-error">
          {{ row.errorMsg }}
        </div>
      </template>
    </el-table-column>

    <el-table-column prop="chunkCount" label="切片数" width="80" />

    <el-table-column label="上传时间" width="170">
      <template #default="{ row }">{{ formatDateTime(row.createTime) }}</template>
    </el-table-column>

    <el-table-column label="操作" width="320" fixed="right">
      <template #default="{ row }">
        <el-button
          v-if="canParse && (row.status === DOC_STATUS.PENDING || row.status === DOC_STATUS.FAILED)"
          link
          type="primary"
          size="small"
          @click="emit('parse', row)"
        >
          解析
        </el-button>
        <!-- 人工重置重试：失败/死信/长时间卡在「解析中」的文档用它复位状态并归还重试预算。
             死信（DEAD）是解析多次失败后被系统收敛的终态，只有重置后才会继续被重试 -->
        <el-button
          v-if="canParse && (
            row.status === DOC_STATUS.FAILED ||
            row.status === DOC_STATUS.DEAD ||
            row.status === DOC_STATUS.PARSING
          )"
          link
          type="warning"
          size="small"
          @click="emit('reset', row)"
        >
          重置重试
        </el-button>
        <el-button
          v-if="canParse && row.status === DOC_STATUS.SUCCESS && row.chunkCount > 0"
          link
          type="primary"
          size="small"
          @click="emit('vectorize', row)"
        >
          向量化
        </el-button>
        <!-- 【P2-21】更新标题/内容：更新成功后后端自动生成一条历史版本快照 -->
        <el-button v-if="canUpdate" link type="primary" size="small" @click="emit('edit', row)">
          编辑
        </el-button>
        <!-- 【P2-21】历史版本：查看版本列表 / 版本详情 / 回滚 -->
        <el-button v-if="canSnapshot" link type="primary" size="small" @click="emit('history', row)">
          历史版本
        </el-button>
        <el-button link type="primary" size="small" @click="emit('download', row)">下载</el-button>
        <el-button v-if="canDelete" link type="danger" size="small" @click="emit('remove', row)">
          删除
        </el-button>
      </template>
    </el-table-column>
  </el-table>
</template>

<script setup lang="ts">
import { DOC_STATUS, docStatusTagType, type DocumentItem } from '@/types/document'
import { formatDateTime, formatFileSize } from '@/utils/format'
import StatusTag from '@/components/base/StatusTag.vue'

/**
 * 文档列表表格（业务组件，只负责展示与事件上抛）
 *
 * 数据加载与增删改由页面负责：表格保持"纯展示 + 事件"，
 * 这样同一个表格可以在不同权限/不同入口下复用，也不会把接口调用散进展示组件。
 */
defineProps<{
  documents: DocumentItem[]
  loading: boolean
  /** 是否可解析/向量化（权限 doc:parse） */
  canParse: boolean
  /** 是否可删除（权限 doc:delete） */
  canDelete: boolean
  /** 【P2-21】是否可更新标题/内容（权限 doc:update） */
  canUpdate: boolean
  /** 【P2-21】是否可查看历史版本（权限 doc:snapshot:list） */
  canSnapshot: boolean
}>()

const emit = defineEmits<{
  parse: [row: DocumentItem]
  reset: [row: DocumentItem]
  vectorize: [row: DocumentItem]
  download: [row: DocumentItem]
  remove: [row: DocumentItem]
  /** 【P2-21】编辑文档（标题/内容） */
  edit: [row: DocumentItem]
  /** 【P2-21】查看历史版本 */
  history: [row: DocumentItem]
}>()
</script>

<style scoped>
.doc-name {
  font-weight: 600;
}

.doc-meta {
  margin-top: 2px;
  font-size: 12px;
}

.parse-progress {
  width: 120px;
  margin-top: 6px;
}

.doc-error {
  margin-top: 4px;
  font-size: 12px;
  color: #f56c6c;
}
</style>
