<template>
  <!-- 【P3-08】检索历史：页面级权限 rag:history:list（见 router/index.ts） -->
  <div class="rag-history-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>检索历史</span>
          <span class="text-muted">只记录检索请求与召回分片，不保存大模型回答内容</span>
        </div>
      </template>

      <!-- 筛选：时间范围 + 知识库 +（管理员）查看范围 -->
      <el-form :model="query" inline label-width="80px">
        <el-form-item label="时间范围">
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
        <el-form-item label="知识库">
          <el-select v-model="query.kbId" placeholder="全部" clearable filterable style="width: 200px">
            <el-option
              v-for="kb in knowledgeBases"
              :key="String(kb.id)"
              :label="kb.name"
              :value="kb.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item v-if="isAdmin" label="查看范围">
          <el-switch
            v-model="query.allUsers"
            inline-prompt
            active-text="全部用户"
            inactive-text="仅自己"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :icon="Search" :loading="loading" @click="handleSearch">查询</el-button>
          <el-button :icon="Refresh" @click="handleReset">重置</el-button>
        </el-form-item>
      </el-form>

      <div class="toolbar">
        <el-button
          v-if="canRemove"
          type="danger"
          plain
          :icon="Delete"
          :disabled="selectedIds.length === 0"
          :loading="removing"
          @click="handleBatchDelete"
        >
          批量删除{{ selectedIds.length ? `（${selectedIds.length}）` : '' }}
        </el-button>
      </div>

      <el-table
        v-loading="loading"
        :data="rows"
        empty-text="暂无检索历史"
        border
        @selection-change="handleSelectionChange"
      >
        <el-table-column type="selection" width="46" />
        <el-table-column label="检索时间" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createTime) }}</template>
        </el-table-column>
        <el-table-column label="检索内容" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">{{ row.queryText }}</template>
        </el-table-column>
        <el-table-column label="知识库" min-width="180">
          <template #default="{ row }">
            <template v-if="row.kbIds.length">
              <el-tag
                v-for="kbId in row.kbIds"
                :key="String(kbId)"
                size="small"
                effect="plain"
                class="kb-tag"
              >
                {{ kbName(kbId) }}
              </el-tag>
            </template>
            <span v-else class="text-muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="会话" width="150" show-overflow-tooltip>
          <template #default="{ row }">
            <el-button
              v-if="row.sessionId"
              link
              type="primary"
              size="small"
              @click="handleFilterSession(row.sessionId)"
            >
              {{ shortSession(row.sessionId) }}
            </el-button>
            <span v-else class="text-muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="模式" width="110" align="center">
          <template #default="{ row }">
            <el-tag :type="row.searchMode === 'parallel' ? 'warning' : 'info'" size="small" effect="light">
              {{ modeLabel(row.searchMode) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)" size="small" effect="light">
              {{ statusLabel(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="召回分片" width="90" align="right">
          <template #default="{ row }">{{ row.chunkCount }}</template>
        </el-table-column>
        <el-table-column label="耗时" width="100" align="right">
          <template #default="{ row }">{{ formatDuration(row.elapsedMs) }}</template>
        </el-table-column>
        <el-table-column v-if="query.allUsers" label="用户ID" width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ ownerLabel(row.userId) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="140" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="handleOpen(row)">查看</el-button>
            <el-button
              v-if="canRemove"
              link
              type="danger"
              size="small"
              :disabled="removing"
              @click="handleDelete(row)"
            >
              删除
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

    <!-- 详情：原始 query / 知识库 / 模式 / 召回分片摘要 / 耗时 / 状态 -->
    <el-dialog v-model="detailVisible" title="检索历史详情" width="760px" :close-on-click-modal="false">
      <el-descriptions v-if="detail" :column="1" border size="small">
        <el-descriptions-item label="检索时间">{{ formatDateTime(detail.createTime) }}</el-descriptions-item>
        <el-descriptions-item label="原始 query">
          <div class="query-block">{{ detail.queryText }}</div>
        </el-descriptions-item>
        <el-descriptions-item label="知识库列表">
          <template v-if="detail.kbIds.length">
            <el-tag
              v-for="kbId in detail.kbIds"
              :key="String(kbId)"
              size="small"
              effect="plain"
              class="kb-tag"
            >
              {{ kbName(kbId) }}（{{ kbId }}）
            </el-tag>
          </template>
          <span v-else class="text-muted">-</span>
        </el-descriptions-item>
        <el-descriptions-item label="检索模式">{{ modeLabel(detail.searchMode) }}</el-descriptions-item>
        <el-descriptions-item label="检索入参">
          topK={{ detail.topK ?? '-' }} · minScore={{ detail.minScore ?? '-' }}
        </el-descriptions-item>
        <el-descriptions-item label="检索状态">
          <el-tag :type="statusTagType(detail.status)" size="small" effect="light">
            {{ statusLabel(detail.status) }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="召回分片数">{{ detail.chunkCount }}</el-descriptions-item>
        <el-descriptions-item label="检索耗时">{{ formatDuration(detail.elapsedMs) }}</el-descriptions-item>
        <el-descriptions-item label="用户ID">
          <span class="mono">{{ detail.userId }}</span>
        </el-descriptions-item>
      </el-descriptions>

      <div v-if="detail" class="summary-title">召回分片摘要（仅 ID 与分数，不含分片正文）</div>
      <div v-if="detail" class="summary-block">{{ detail.chunkSummary || '（本次没有召回分片）' }}</div>

      <!-- 【P3-09】结果反馈：点赞/点踩；同一检索记录只有一条反馈，切换即覆盖 -->
      <div v-if="detail && canFeedback" class="feedback-block">
        <div class="feedback-title">
          <span>这次检索结果有帮助吗？</span>
          <el-tag v-if="feedback" type="info" size="small" effect="plain">
            已提交：{{ feedbackTypeLabel(feedback.feedbackType) }} · {{ formatDateTime(feedback.updateTime) }}
          </el-tag>
          <span v-else-if="!feedbackLoading" class="text-muted">尚未反馈</span>
          <span v-if="feedbackLoading" class="text-muted">反馈加载中…</span>
        </div>

        <div class="feedback-actions">
          <el-button
            :type="feedback?.feedbackType === 'like' ? 'primary' : 'default'"
            :disabled="feedbackSubmitting || feedbackLoading"
            :loading="feedbackSubmitting && pendingType === 'like'"
            @click="handleFeedback('like')"
          >
            👍 有帮助
          </el-button>
          <el-button
            :type="feedback?.feedbackType === 'dislike' ? 'danger' : 'default'"
            :disabled="feedbackSubmitting || feedbackLoading"
            :loading="feedbackSubmitting && pendingType === 'dislike'"
            @click="handleFeedback('dislike')"
          >
            👎 没帮助
          </el-button>
        </div>

        <!-- 点踩时展开评语输入（可留空直接提交） -->
        <div v-if="showCommentBox" class="feedback-comment">
          <el-input
            v-model="dislikeComment"
            type="textarea"
            :rows="3"
            :maxlength="FEEDBACK_COMMENT_MAX"
            show-word-limit
            placeholder="可以补充说明哪里不对（可选），例如：召回内容与问题无关 / 缺少关键条款"
          />
          <div class="feedback-comment__actions">
            <el-button
              type="danger"
              :loading="feedbackSubmitting"
              :disabled="feedbackSubmitting"
              @click="submitDislike"
            >
              提交反馈
            </el-button>
            <el-button :disabled="feedbackSubmitting" @click="showCommentBox = false">取消</el-button>
          </div>
        </div>
      </div>

      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P3-08】检索历史页面。
 *
 * 权限：
 *  - 页面级 `rag:history:list`（路由 meta.permission）；
 *  - 「删除 / 批量删除」受 `rag:history:remove` 控制；
 *  - 管理员（ROLE_ADMIN）额外可以勾选「查看范围 = 全部用户」查看全量记录
 *    （后端仍只允许删除本人记录）。
 *
 * 页面只展示检索侧信息（query、知识库、模式、召回分片摘要、耗时、状态），
 * 不展示也不存在大模型回答内容。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Refresh, Search } from '@element-plus/icons-vue'
import { batchDeleteRagHistory, deleteRagHistory, pageRagHistory } from '@/api/ragHistory'
import { getHistoryFeedbackDetail, getMyRagFeedback, submitRagFeedback } from '@/api/ragFeedback'
import { listKnowledgeBases } from '@/api/knowledgebase'
import { useUserStore } from '@/stores/user'
import { formatDateTime, formatDuration } from '@/utils/format'
import type { KnowledgeBase } from '@/types/knowledgebase'
import type { SnowflakeId } from '@/types/api'
import type { RagQueryHistoryItem, RagQueryHistoryQuery } from '@/types/ragHistory'
import { FEEDBACK_COMMENT_MAX, type RagFeedbackType, type RagQueryFeedbackItem } from '@/types/ragFeedback'

const route = useRoute()
const userStore = useUserStore()

/** 是否有删除权限（rag:history:remove） */
const canRemove = computed(() => userStore.hasPermission('rag:history:remove'))

/** 【P3-09】是否有反馈提交权限（rag:feedback:submit） */
const canFeedback = computed(() => userStore.hasPermission('rag:feedback:submit'))

/** 是否管理员：仅管理员可切换"查看全部用户" */
const isAdmin = computed(() => userStore.roles.includes('ROLE_ADMIN'))

const loading = ref(false)
const removing = ref(false)
const rows = ref<RagQueryHistoryItem[]>([])
const total = ref(0)
const knowledgeBases = ref<KnowledgeBase[]>([])
const selectedIds = ref<SnowflakeId[]>([])
const timeRange = ref<[string, string] | null>(null)

const detailVisible = ref(false)
const detail = ref<RagQueryHistoryItem | null>(null)

/** 【P3-09】详情弹窗内的反馈状态 */
const feedback = ref<RagQueryFeedbackItem | null>(null)
const feedbackLoading = ref(false)
const feedbackSubmitting = ref(false)
const pendingType = ref<RagFeedbackType | null>(null)
const showCommentBox = ref(false)
const dislikeComment = ref('')

const query = reactive<RagQueryHistoryQuery>({
  startTime: null,
  endTime: null,
  kbId: null,
  allUsers: false,
  sessionId: null,
  current: 1,
  size: 10
})

/** 知识库ID → 名称（后端只回传ID，展示时映射成可读名称） */
const kbNameMap = computed<Record<string, string>>(() => {
  const map: Record<string, string> = {}
  knowledgeBases.value.forEach((kb) => {
    map[String(kb.id)] = kb.name
  })
  return map
})

/**
 * 知识库名称（未知ID回退为原ID，避免展示空白）
 *
 * @param kbId 知识库ID
 * @returns 展示名
 */
function kbName(kbId: SnowflakeId): string {
  return kbNameMap.value[String(kbId)] ?? `知识库 ${kbId}`
}

/**
 * 归属展示：本人显示"本人"，他人显示用户ID（管理员查看全部时用）
 *
 * @param userId 用户ID
 * @returns 展示文本
 */
function ownerLabel(userId: SnowflakeId): string {
  const currentId = userStore.userInfo?.id
  return currentId !== undefined && String(currentId) === String(userId)
    ? `本人（${userId}）`
    : String(userId)
}

/**
 * 检索模式中文
 *
 * @param mode 模式
 * @returns 展示文本
 */
function modeLabel(mode?: string): string {
  return mode === 'parallel' ? '多库并行' : '单库'
}

/**
 * 检索状态中文
 *
 * @param status 状态
 * @returns 展示文本
 */
function statusLabel(status?: string): string {
  switch (status) {
    case 'partial_fail':
      return '部分失败'
    case 'fail':
      return '失败'
    default:
      return '成功'
  }
}

/**
 * 状态标签样式
 *
 * @param status 状态
 * @returns Element Plus tag 类型
 */
function statusTagType(status?: string): 'success' | 'warning' | 'danger' {
  switch (status) {
    case 'partial_fail':
      return 'warning'
    case 'fail':
      return 'danger'
    default:
      return 'success'
  }
}

/** 加载知识库下拉（失败不影响列表展示） */
async function loadKnowledgeBases(): Promise<void> {
  try {
    knowledgeBases.value = await listKnowledgeBases()
  } catch {
    knowledgeBases.value = []
  }
}

/** 加载当前页 */
async function load(): Promise<void> {
  loading.value = true
  try {
    query.startTime = timeRange.value?.[0] ?? null
    query.endTime = timeRange.value?.[1] ?? null
    const page = await pageRagHistory({ ...query })
    rows.value = page.records
    total.value = page.total
  } finally {
    loading.value = false
  }
}

/**
 * 【P4-03】会话ID 缩写展示（完整ID太长，撑破表格列）。
 *
 * @param sessionId 会话ID
 * @returns 前 8 位 + 省略
 */
function shortSession(sessionId?: string | null): string {
  if (!sessionId) {
    return '-'
  }
  return sessionId.length > 10 ? `${sessionId.slice(0, 8)}…` : sessionId
}

/**
 * 【P4-03】按会话筛选（问答界面展开历史会话卡片时，前端也走同一口径）。
 *
 * @param sessionId 会话ID
 */
function handleFilterSession(sessionId?: string | null): void {
  if (!sessionId) {
    return
  }
  query.sessionId = sessionId
  query.current = 1
  void load()
}

/** 查询（回到第一页） */
function handleSearch(): void {
  query.current = 1
  void load()
}

/** 重置筛选条件 */
function handleReset(): void {
  query.sessionId = null
  timeRange.value = null
  query.kbId = null
  query.allUsers = false
  query.startTime = null
  query.endTime = null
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
 * 表格勾选变化
 *
 * @param selection 选中的行
 */
function handleSelectionChange(selection: RagQueryHistoryItem[]): void {
  selectedIds.value = selection.map((item) => item.id)
}

/**
 * 查看详情（同时回显本人已提交的反馈）
 *
 * @param row 记录行
 */
function handleOpen(row: RagQueryHistoryItem): void {
  detail.value = row
  detailVisible.value = true
  void loadFeedback(row.id)
}

// ==================================================================
// 【P3-09】检索结果反馈
// ==================================================================

/**
 * 反馈类型中文
 *
 * @param type 反馈类型
 * @returns 展示文本
 */
function feedbackTypeLabel(type?: string): string {
  return type === 'dislike' ? '没帮助' : '有帮助'
}

/**
 * 加载本人对某条检索历史的反馈（失败不影响历史查看，只把反馈区置为空）
 *
 * @param historyId 检索历史ID
 */
async function loadFeedback(historyId: SnowflakeId): Promise<void> {
  feedback.value = null
  showCommentBox.value = false
  dislikeComment.value = ''
  feedbackLoading.value = true
  try {
    const existing = await getMyRagFeedback(historyId)
    feedback.value = existing
    if (existing?.feedbackType === 'dislike') {
      dislikeComment.value = existing.feedbackComment ?? ''
    }
  } catch {
    feedback.value = null
  } finally {
    feedbackLoading.value = false
  }
}

/**
 * 点击点赞/点踩
 *
 * 点赞：直接提交（切换类型会清空旧评语，避免"点赞却留着点踩时的抱怨文案"）；
 * 点踩：先展开评语输入框，由"提交反馈"按钮真正提交（评语可留空）。
 *
 * @param type 反馈类型
 */
async function handleFeedback(type: RagFeedbackType): Promise<void> {
  if (!detail.value || feedbackSubmitting.value || feedbackLoading.value) {
    // 状态锁：提交中/加载中忽略重复点击，保证同一记录不会并发提交多条
    return
  }
  if (type === 'dislike') {
    dislikeComment.value = feedback.value?.feedbackType === 'dislike'
      ? (feedback.value.feedbackComment ?? '')
      : ''
    showCommentBox.value = true
    return
  }
  showCommentBox.value = false
  await doSubmit('like', null)
}

/** 提交点踩反馈（含可选评语） */
async function submitDislike(): Promise<void> {
  await doSubmit('dislike', dislikeComment.value)
}

/**
 * 真正提交反馈
 *
 * @param type    反馈类型
 * @param comment 评语（可空）
 */
async function doSubmit(type: RagFeedbackType, comment: string | null): Promise<void> {
  if (!detail.value || feedbackSubmitting.value) {
    return
  }
  feedbackSubmitting.value = true
  pendingType.value = type
  try {
    feedback.value = await submitRagFeedback(detail.value.id, type, comment)
    ElMessage.success(type === 'like' ? '已记录：有帮助 👍' : '已记录：没帮助 👎，感谢反馈')
    showCommentBox.value = false
  } finally {
    feedbackSubmitting.value = false
    pendingType.value = null
  }
}

/**
 * 从反馈管理页跳转进入：直接打开对应检索历史的详情（本人或管理员可读）
 *
 * @param historyId 检索历史ID
 */
async function openFromJump(historyId: string): Promise<void> {
  detailVisible.value = true
  try {
    const payload = await getHistoryFeedbackDetail(historyId)
    detail.value = payload.history
    feedback.value = payload.feedback
    if (payload.feedback?.feedbackType === 'dislike') {
      dislikeComment.value = payload.feedback.feedbackComment ?? ''
    }
  } catch {
    detailVisible.value = false
    detail.value = null
    ElMessage.warning('该检索历史不存在或无权查看')
  } finally {
    await load()
  }
}

/**
 * 单条删除（二次确认）
 *
 * @param row 记录行
 */
async function handleDelete(row: RagQueryHistoryItem): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认删除这条检索历史？\n「${row.queryText}」`,
      '删除确认',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  removing.value = true
  try {
    const removed = await deleteRagHistory(row.id)
    ElMessage.success(removed > 0 ? '已删除 1 条检索历史' : '记录不存在或已删除')
    await load()
  } finally {
    removing.value = false
  }
}

/** 批量删除（二次确认） */
async function handleBatchDelete(): Promise<void> {
  if (selectedIds.value.length === 0) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `确认删除选中的 ${selectedIds.value.length} 条检索历史？删除后不可恢复。`,
      '批量删除确认',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  removing.value = true
  try {
    const removed = await batchDeleteRagHistory(selectedIds.value)
    ElMessage.success(`已删除 ${removed} 条检索历史`)
    selectedIds.value = []
    await load()
  } finally {
    removing.value = false
  }
}

onMounted(() => {
  void loadKnowledgeBases()
  // 【P3-09】支持从反馈管理页带 historyId 跳转进来直接打开详情
  const jumpId = route.query.historyId
  if (typeof jumpId === 'string' && jumpId.length > 0) {
    void openFromJump(jumpId)
    return
  }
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

.toolbar {
  margin-bottom: 12px;
}

.kb-tag {
  margin-right: 6px;
}

.mono {
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}

.text-muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.query-block {
  padding: 6px 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: #fafafa;
  line-height: 1.6;
  word-break: break-all;
  white-space: pre-wrap;
}

.summary-title {
  margin: 16px 0 6px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.summary-block {
  max-height: 200px;
  overflow: auto;
  padding: 8px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: #fafafa;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.7;
  word-break: break-all;
  white-space: pre-wrap;
}

/* 【P3-09】反馈区 */
.feedback-block {
  margin-top: 18px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: #fbfdff;
}

.feedback-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.feedback-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 10px;
}

.feedback-comment {
  margin-top: 10px;
}

.feedback-comment__actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 10px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
