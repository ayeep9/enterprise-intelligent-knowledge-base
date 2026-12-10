<template>
  <!-- 【P3-09】反馈管理：仅管理员可见（页面级权限 rag:feedback:list，见 router/index.ts） -->
  <div class="rag-feedback-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>检索结果反馈</span>
          <span class="text-muted">用于 RAG 检索质量评估：点赞/点踩与用户评语（管理员只读）</span>
        </div>
      </template>

      <!-- 筛选：时间范围 + 反馈类型 -->
      <el-form :model="query" inline label-width="80px">
        <el-form-item label="提交时间">
          <el-date-picker
            v-model="timeRange"
            type="datetimerange"
            range-separator="至"
            start-placeholder="开始时间"
            end-placeholder="结束时间"
            value-format="YYYY-MM-DD HH:mm:ss"
            style="width: 380px"
          />
        </el-form-item>
        <el-form-item label="反馈类型">
          <el-radio-group v-model="typeFilter">
            <el-radio-button :value="undefined">全部</el-radio-button>
            <el-radio-button value="like">👍 点赞</el-radio-button>
            <el-radio-button value="dislike">👎 点踩</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :icon="Search" :loading="loading" @click="handleSearch">查询</el-button>
          <el-button :icon="Refresh" @click="handleReset">重置</el-button>
        </el-form-item>
      </el-form>

      <el-table v-loading="loading" :data="rows" empty-text="暂无反馈记录" border>
        <el-table-column label="反馈" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="row.feedbackType === 'dislike' ? 'danger' : 'success'" size="small" effect="light">
              {{ feedbackTypeLabel(row.feedbackType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="检索 query" min-width="220" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.queryText">{{ row.queryText }}</span>
            <span v-else class="text-muted">（关联检索历史已删除）</span>
          </template>
        </el-table-column>
        <el-table-column label="评语" min-width="260" show-overflow-tooltip>
          <template #default="{ row }">
            <span :class="{ 'text-muted': !row.feedbackComment }">{{ row.feedbackComment || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="用户ID" width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.userId }}</span>
          </template>
        </el-table-column>
        <el-table-column label="检索历史ID" width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.queryHistoryId }}</span>
          </template>
        </el-table-column>
        <el-table-column label="提交时间" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createTime) }}</template>
        </el-table-column>
        <el-table-column label="最近更新" width="170">
          <template #default="{ row }">{{ formatDateTime(row.updateTime) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="180" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="handleOpen(row)">反馈详情</el-button>
            <el-button
              link
              type="primary"
              size="small"
              :disabled="row.historyAvailable === false"
              @click="handleJump(row)"
            >
              检索历史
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

    <!-- 反馈详情 -->
    <el-dialog v-model="detailVisible" title="反馈详情" width="680px" :close-on-click-modal="false">
      <el-descriptions v-if="detail" :column="1" border size="small">
        <el-descriptions-item label="反馈类型">
          <el-tag :type="detail.feedbackType === 'dislike' ? 'danger' : 'success'" size="small" effect="light">
            {{ feedbackTypeLabel(detail.feedbackType) }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="检索 query">
          <div class="query-block">{{ detail.queryText || '（关联检索历史已删除）' }}</div>
        </el-descriptions-item>
        <el-descriptions-item label="用户评语">
          <div class="comment-block">{{ detail.feedbackComment || '（未填写评语）' }}</div>
        </el-descriptions-item>
        <el-descriptions-item label="提交用户ID">
          <span class="mono">{{ detail.userId }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="检索历史ID">
          <span class="mono">{{ detail.queryHistoryId }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="首次提交时间">{{ formatDateTime(detail.createTime) }}</el-descriptions-item>
        <el-descriptions-item label="最近更新时间">{{ formatDateTime(detail.updateTime) }}</el-descriptions-item>
      </el-descriptions>

      <template #footer>
        <el-button
          type="primary"
          :disabled="detail?.historyAvailable === false"
          @click="detail && handleJump(detail)"
        >
          查看对应检索历史
        </el-button>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P3-09】检索结果反馈管理页面（仅管理员）。
 *
 * 权限：页面级 `rag:feedback:list`（只授予 ROLE_ADMIN）。
 * 本页<b>只读</b>：管理员可查看全量反馈与关联检索历史，但不能修改/删除用户反馈
 * （后端也没有提供对应接口）。
 */
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Refresh, Search } from '@element-plus/icons-vue'
import { pageRagFeedback } from '@/api/ragFeedback'
import { formatDateTime } from '@/utils/format'
import type { RagQueryFeedbackItem, RagQueryFeedbackQuery } from '@/types/ragFeedback'

const router = useRouter()

const loading = ref(false)
const rows = ref<RagQueryFeedbackItem[]>([])
const total = ref(0)
const timeRange = ref<[string, string] | null>(null)
const typeFilter = ref<string | undefined>(undefined)

const detailVisible = ref(false)
const detail = ref<RagQueryFeedbackItem | null>(null)

const query = reactive<RagQueryFeedbackQuery>({
  startTime: null,
  endTime: null,
  feedbackType: undefined,
  current: 1,
  size: 10
})

/**
 * 反馈类型中文
 *
 * @param type 反馈类型
 * @returns 展示文本
 */
function feedbackTypeLabel(type?: string): string {
  return type === 'dislike' ? '👎 点踩' : '👍 点赞'
}

/** 加载当前页 */
async function load(): Promise<void> {
  loading.value = true
  try {
    query.startTime = timeRange.value?.[0] ?? null
    query.endTime = timeRange.value?.[1] ?? null
    query.feedbackType = typeFilter.value
    const page = await pageRagFeedback({ ...query })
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
  timeRange.value = null
  typeFilter.value = undefined
  query.startTime = null
  query.endTime = null
  query.feedbackType = undefined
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
 * 打开反馈详情
 *
 * @param row 反馈行
 */
function handleOpen(row: RagQueryFeedbackItem): void {
  detail.value = row
  detailVisible.value = true
}

/**
 * 跳转到对应的检索历史详情（检索历史页按 historyId 参数自动打开弹窗）
 *
 * @param row 反馈行
 */
function handleJump(row: RagQueryFeedbackItem): void {
  if (row.historyAvailable === false) {
    return
  }
  detailVisible.value = false
  void router.push({ path: '/rag-history', query: { historyId: String(row.queryHistoryId) } })
}

onMounted(() => {
  void load()
})
</script>

<style scoped>
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.mono {
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}

.text-muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.query-block,
.comment-block {
  padding: 6px 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: #fafafa;
  line-height: 1.6;
  word-break: break-all;
  white-space: pre-wrap;
}

.comment-block {
  max-height: 160px;
  overflow: auto;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
