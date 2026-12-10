<template>
  <!-- 【P2-27】任务告警消息：仅管理员与知识库管理员可见（页面级权限 async:msg:list，见 router/index.ts） -->
  <div class="async-message-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>任务告警消息</span>
          <div class="header-right">
            <el-tag v-if="unreadCount > 0" type="danger" effect="dark" size="small">
              未读 {{ unreadCount }}
            </el-tag>
            <el-tag v-else type="info" effect="plain" size="small">全部已读</el-tag>
          </div>
        </div>
      </template>

      <el-form :model="query" inline label-width="70px">
        <el-form-item label="读取状态">
          <el-radio-group v-model="readFilter" @change="handleSearch">
            <el-radio-button :value="undefined">全部</el-radio-button>
            <el-radio-button :value="0">未读</el-radio-button>
            <el-radio-button :value="1">已读</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item>
          <el-button :icon="Refresh" :loading="loading" @click="handleSearch">刷新</el-button>
          <el-button
            v-if="canRead"
            type="primary"
            plain
            :icon="Select"
            :disabled="unreadCount === 0"
            :loading="marking"
            @click="handleReadAll"
          >
            全部标为已读
          </el-button>
        </el-form-item>
      </el-form>

      <el-table v-loading="loading" :data="rows" empty-text="暂无告警消息" border>
        <el-table-column label="状态" width="90" align="center">
          <template #default="{ row }">
            <el-tag v-if="!row.readFlag" type="danger" size="small" effect="dark">未读</el-tag>
            <el-tag v-else type="info" size="small" effect="plain">已读</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="标题" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">
            <!-- 未读标红加粗（需求：区分已读/未读，未读标红） -->
            <span :class="{ 'unread-title': !row.readFlag }">{{ row.title }}</span>
          </template>
        </el-table-column>
        <el-table-column label="内容摘要" min-width="300" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="text-muted">{{ row.content || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="关联任务" width="230" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ row.taskId || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createTime ?? undefined) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="150" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="handleOpen(row)">查看</el-button>
            <el-button
              v-if="row.taskId"
              link
              type="primary"
              size="small"
              @click="handleJump(row)"
            >
              任务详情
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

    <!-- 消息详情（打开即标记已读） -->
    <el-dialog v-model="detailVisible" title="告警消息详情" width="720px" :close-on-click-modal="false">
      <el-descriptions v-if="detail" :column="1" border size="small">
        <el-descriptions-item label="标题">
          <span :class="{ 'unread-title': !detail.readFlag }">{{ detail.title }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="时间">{{ formatDateTime(detail.createTime ?? undefined) }}</el-descriptions-item>
        <el-descriptions-item label="关联任务">
          <span class="mono">{{ detail.taskId || '-' }}</span>
        </el-descriptions-item>
      </el-descriptions>
      <div v-if="detail" class="message-content">{{ detail.content || '（无正文）' }}</div>

      <template #footer>
        <el-button v-if="detail?.taskId" type="primary" @click="handleJump(detail)">查看对应异步任务</el-button>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-27】任务告警消息页面。
 *
 * 展示异步任务产生的站内告警（任务失败 / 任务疑似卡住），未读标红、未读优先；
 * 点击查看即标记已读，可一键"全部标为已读"，并可从消息跳到对应的异步任务详情。
 *
 * 权限：页面级 `async:msg:list`；"全部标为已读"受 `async:msg:read` 控制。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Select } from '@element-plus/icons-vue'
import { getUnreadMessageCount, pageAsyncMessages, readAllAsyncMessages, readAsyncMessage } from '@/api/asyncMessage'
import { useUserStore } from '@/stores/user'
import { formatDateTime } from '@/utils/format'
import type { AsyncMessageItem, AsyncMessageQuery } from '@/types/asyncMessage'

const router = useRouter()
const userStore = useUserStore()

/** 是否可标记已读（权限 async:msg:read） */
const canRead = computed(() => userStore.hasPermission('async:msg:read'))

const loading = ref(false)
const marking = ref(false)
const rows = ref<AsyncMessageItem[]>([])
const total = ref(0)
const unreadCount = ref(0)

const detailVisible = ref(false)
const detail = ref<AsyncMessageItem | null>(null)

/** 读取状态筛选（undefined=全部） */
const readFilter = ref<number | undefined>(undefined)

const query = reactive<AsyncMessageQuery>({
  readFlag: undefined,
  current: 1,
  size: 10
})

/** 加载列表与未读数 */
async function load(): Promise<void> {
  loading.value = true
  try {
    query.readFlag = readFilter.value
    const page = await pageAsyncMessages({ ...query })
    rows.value = page.records
    total.value = page.total
    unreadCount.value = await getUnreadMessageCount()
  } finally {
    loading.value = false
  }
}

/** 筛选变化后回到第一页 */
function handleSearch(): void {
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
 * 查看消息详情（后端同时标记已读，随后刷新列表与未读数）
 *
 * @param row 消息行
 */
async function handleOpen(row: AsyncMessageItem): Promise<void> {
  detail.value = await readAsyncMessage(row.msgId)
  detailVisible.value = true
  await load()
}

/**
 * 跳转到对应的异步任务详情（任务页面按 taskId 参数自动打开详情弹窗）
 *
 * @param row 消息行或详情
 */
function handleJump(row: AsyncMessageItem): void {
  if (!row.taskId) {
    return
  }
  detailVisible.value = false
  void router.push({ path: '/async-task', query: { taskId: row.taskId } })
}

/** 全部标为已读（二次确认） */
async function handleReadAll(): Promise<void> {
  try {
    await ElMessageBox.confirm('确认把当前账号的全部未读告警消息标记为已读？', '批量已读', {
      type: 'info',
      confirmButtonText: '确认',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  marking.value = true
  try {
    const marked = await readAllAsyncMessages()
    ElMessage.success(`已标记 ${marked} 条消息为已读`)
    await load()
  } finally {
    marking.value = false
  }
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
}

.header-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.unread-title {
  color: var(--el-color-danger);
  font-weight: 600;
}

.mono {
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}

.message-content {
  margin-top: 12px;
  max-height: 320px;
  overflow: auto;
  padding: 10px 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: #fafafa;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-all;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
