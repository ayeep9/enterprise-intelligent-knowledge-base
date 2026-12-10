<template>
  <!-- 【P2-14】系统操作审计日志：仅管理员可见（页面权限 audit:log:list，见 router/index.ts） -->
  <div class="audit-log-view">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>系统操作审计日志</span>
          <el-tag type="info" effect="plain">只读 · 不可篡改</el-tag>
        </div>
      </template>

      <el-form :model="query" inline label-width="80px">
        <el-form-item label="操作人">
          <el-select v-model="query.operatorId" placeholder="全部" clearable filterable style="width: 170px">
            <el-option
              v-for="user in users"
              :key="user.id"
              :label="user.nickname ? `${user.username}(${user.nickname})` : user.username"
              :value="user.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="模块">
          <el-select v-model="query.module" placeholder="全部" clearable style="width: 150px">
            <el-option v-for="item in MODULES" :key="item" :label="item" :value="item" />
          </el-select>
        </el-form-item>
        <el-form-item label="操作类型">
          <el-input v-model="query.action" placeholder="如 DELETE / RETRY" clearable style="width: 170px" />
        </el-form-item>
        <!-- 【P2-20】业务维度筛选：知识库ID / 文档ID（精确匹配，可单独或组合） -->
        <el-form-item label="知识库ID">
          <el-input v-model="query.kbId" placeholder="精确匹配知识库ID" clearable style="width: 180px" />
        </el-form-item>
        <el-form-item label="文档ID">
          <el-input v-model="query.docId" placeholder="精确匹配文档ID" clearable style="width: 180px" />
        </el-form-item>
        <el-form-item label="时间范围">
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
          <el-button v-if="canExport" type="warning" plain :icon="Download" @click="handleExport">
            导出（最多 1000 条）
          </el-button>
        </el-form-item>
      </el-form>

      <el-table v-loading="loading" :data="rows" row-key="id" border>
        <el-table-column prop="operatorName" label="操作人" width="160" show-overflow-tooltip />
        <el-table-column prop="operateTime" label="操作时间" width="180" />
        <el-table-column prop="operateIp" label="IP" width="140" />
        <el-table-column prop="module" label="模块" width="120" />
        <el-table-column prop="action" label="操作类型" width="170" />
        <el-table-column label="业务对象" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.targetName || row.targetId || '-' }}</template>
        </el-table-column>
        <!-- 【P2-20】业务维度列：历史记录为 NULL 时展示 - -->
        <el-table-column label="知识库ID" width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.kbId ?? '-' }}</template>
        </el-table-column>
        <el-table-column label="文档ID" width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.docId ?? '-' }}</template>
        </el-table-column>
        <el-table-column label="结果" width="90" align="center">
          <template #default="{ row }">
            <el-tag :type="row.result === 'SUCCESS' ? 'success' : 'danger'" size="small" effect="light">
              {{ row.result === 'SUCCESS' ? '成功' : '失败' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="durationMs" label="耗时(ms)" width="100" align="center" />
        <el-table-column label="操作" width="90" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">详情</el-button>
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

    <el-dialog v-model="detailVisible" title="审计日志详情" width="860px">
      <el-descriptions v-if="detail" :column="2" border>
        <el-descriptions-item label="日志ID">{{ detail.id }}</el-descriptions-item>
        <el-descriptions-item label="操作人">{{ detail.operatorName || '-' }}</el-descriptions-item>
        <el-descriptions-item label="操作时间">{{ detail.operateTime }}</el-descriptions-item>
        <el-descriptions-item label="操作IP">{{ detail.operateIp || '-' }}</el-descriptions-item>
        <el-descriptions-item label="模块">{{ detail.module }}</el-descriptions-item>
        <el-descriptions-item label="操作类型">{{ detail.action }}</el-descriptions-item>
        <el-descriptions-item label="业务对象ID">{{ detail.targetId ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="业务对象名称">{{ detail.targetName || '-' }}</el-descriptions-item>
        <!-- 【P2-20】业务维度：历史记录为 NULL -->
        <el-descriptions-item label="知识库ID">{{ detail.kbId ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="文档ID">{{ detail.docId ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="结果">
          <el-tag :type="detail.result === 'SUCCESS' ? 'success' : 'danger'" size="small" effect="light">
            {{ detail.result === 'SUCCESS' ? '成功' : '失败' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="耗时(ms)">{{ detail.durationMs ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="UA" :span="2">{{ detail.userAgent || '-' }}</el-descriptions-item>
        <el-descriptions-item v-if="detail.errorMsg" label="错误信息" :span="2">
          {{ detail.errorMsg }}
        </el-descriptions-item>
        <el-descriptions-item label="操作前快照" :span="2">
          <pre class="snapshot">{{ pretty(detail.beforeSnapshot) }}</pre>
        </el-descriptions-item>
        <el-descriptions-item label="操作后快照" :span="2">
          <pre class="snapshot">{{ pretty(detail.afterSnapshot) }}</pre>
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
 * 【P2-14 / P2-20】系统操作审计日志页面（RuoYi-Vue 风格）
 *
 * 权限标识：`audit:log:list`（页面/查询/详情）、`audit:log:export`（导出），仅 ROLE_ADMIN。
 *
 * 【P2-20】筛选栏新增「知识库ID」「文档ID」两个输入框（精确匹配，可单独或组合），
 * 表格与详情弹窗新增对应两列/两行，导出 CSV 同步携带这两列；
 * 原有筛选、分页、详情、导出交互保持不变。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Download, Refresh, Search } from '@element-plus/icons-vue'
import { buildAuditExportUrl, getAuditLog, pageAuditLogs } from '@/api/auditLog'
import { pageSystemUsers, type SystemUserItem } from '@/api/systemUser'
import { useUserStore } from '@/stores/user'
import type { AuditLogItem } from '@/types/auditLog'

/** 模块枚举（与后端 @AuditLog(module=...) 保持一致） */
const MODULES = ['KB', 'DOCUMENT', 'DEAD_LETTER', 'RECYCLE', 'TASK']

const userStore = useUserStore()
const canExport = computed(() => userStore.hasPermission('audit:log:export'))

const loading = ref(false)
const rows = ref<AuditLogItem[]>([])
const total = ref(0)
const users = ref<SystemUserItem[]>([])
const timeRange = ref<[string, string] | null>(null)

const detailVisible = ref(false)
const detail = ref<AuditLogItem | null>(null)

/** 筛选条件（kbId/docId 以字符串承接输入框，提交前归一化） */
const query = reactive<{
  operatorId: string | number | null
  module: string | null
  action: string
  kbId: string
  docId: string
  current: number
  size: number
}>({ operatorId: null, module: null, action: '', kbId: '', docId: '', current: 1, size: 10 })

/**
 * 把输入框内容归一化为"合法的ID或 null"
 *
 * <p>只接受纯数字：既避免把非法输入发给后端（会得到 10001 参数错误），
 * 也保证"空输入 = 不做该条件过滤"的语义（后端据此不会过滤掉 kb_id/doc_id 为 NULL 的历史记录）。</p>
 *
 * @param value 输入值
 * @returns 合法的ID字符串或 null
 */
function normalizedId(value: string): string | null {
  const text = value?.trim()
  if (!text || !/^\d+$/.test(text)) {
    return null
  }
  return text
}

async function loadData() {
  loading.value = true
  try {
    const page = await pageAuditLogs({
      operatorId: query.operatorId ?? null,
      module: query.module ?? null,
      action: query.action && query.action.trim() ? query.action.trim() : null,
      kbId: normalizedId(query.kbId),
      docId: normalizedId(query.docId),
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
  query.operatorId = null
  query.module = null
  query.action = ''
  query.kbId = ''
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

async function openDetail(row: AuditLogItem) {
  detail.value = row
  detailVisible.value = true
  try {
    detail.value = await getAuditLog(row.id)
  } catch {
    // 详情失败保留列表数据
  }
}

/** 导出：二次确认（提示上限）→ 打开带鉴权的下载链接 */
async function handleExport() {
  try {
    await ElMessageBox.confirm(
      `将按当前筛选条件导出审计日志（CSV，Excel 可直接打开），单次最多 1000 条。确认导出？`,
      '导出确认',
      { type: 'warning', confirmButtonText: '确认导出', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    const token = userStore.token
    const response = await fetch(buildAuditExportUrl({
      operatorId: query.operatorId ?? null,
      module: query.module ?? null,
      action: query.action ?? null,
      kbId: normalizedId(query.kbId),
      docId: normalizedId(query.docId),
      startTime: timeRange.value?.[0] ?? null,
      endTime: timeRange.value?.[1] ?? null,
      current: 1,
      size: 1000
    }), { headers: token ? { Authorization: `Bearer ${token}` } : {} })
    if (!response.ok) {
      throw new Error(`导出失败（HTTP ${response.status}）`)
    }
    const blob = await response.blob()
    const url = window.URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `audit-log-${Date.now()}.csv`
    link.click()
    window.URL.revokeObjectURL(url)
    ElMessage.success('导出已开始下载')
  } catch (error) {
    ElMessage.error((error as Error).message || '导出失败')
  }
}

/** JSON 美化（非 JSON 时原样返回） */
function pretty(text?: string | null): string {
  if (!text) {
    return '-'
  }
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch {
    return text
  }
}

onMounted(async () => {
  loadData()
  try {
    users.value = (await pageSystemUsers()).records ?? []
  } catch {
    // 用户列表失败不影响审计查询
  }
})
</script>

<style scoped>
.audit-log-view {
  padding: 16px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.snapshot {
  background: var(--el-fill-color-light);
  border-radius: 4px;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.6;
  margin: 0;
  max-height: 220px;
  overflow: auto;
  padding: 8px;
  white-space: pre-wrap;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
