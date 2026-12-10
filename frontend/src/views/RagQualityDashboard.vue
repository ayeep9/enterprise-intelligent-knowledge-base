<template>
  <!-- 【P3-10】检索质量看板：页面级权限 rag:quality:view（见 router/index.ts） -->
  <div class="rag-quality-view">
    <!-- 【P3-10 / P3-11】同一页面两个页签：质量大盘 + 失败案例挖掘（权限码一致，不新增路由） -->
    <el-tabs v-model="activeTab" class="quality-tabs">
      <el-tab-pane label="质量大盘" name="overview">
    <!-- 工具栏：时间范围（最大 90 天）+ 刷新 -->
    <el-card shadow="never" class="section-card">
      <div class="toolbar">
        <el-radio-group v-model="rangeKey" size="default">
          <el-radio-button value="7d">近 7 天</el-radio-button>
          <el-radio-button value="30d">近 30 天</el-radio-button>
          <el-radio-button value="90d">近 90 天</el-radio-button>
          <el-radio-button value="custom">自定义</el-radio-button>
        </el-radio-group>

        <el-date-picker
          v-if="rangeKey === 'custom'"
          v-model="customRange"
          type="datetimerange"
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          value-format="YYYY-MM-DD HH:mm:ss"
          :disabled-date="disabledFutureDate"
          style="width: 380px"
          @change="handleRangeChange"
        />

        <div class="toolbar-right">
          <el-button type="primary" :icon="Refresh" :loading="loading" @click="loadAll">
            查询
          </el-button>
          <span v-if="lastRefreshAt" class="text-muted">最近查询：{{ lastRefreshAt }}</span>
        </div>
      </div>
      <div class="toolbar-tip text-muted">
        统计口径：按检索发生时间聚合（反馈按其所属检索的时间归属区间）；单次查询最多 90 天；
        知识库管理员仅统计自己可读的知识库范围。
      </div>
    </el-card>

    <!-- 大盘卡片 -->
    <el-row :gutter="16" class="section-row">
      <el-col :xs="12" :sm="8" :md="4">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">总检索量</div>
          <div class="stat-card__value">{{ overview?.totalCount ?? 0 }}</div>
          <div class="stat-card__hint">有效 {{ overview?.validCount ?? 0 }} 次</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :md="4">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">有效反馈量</div>
          <div class="stat-card__value">{{ overview?.feedbackCount ?? 0 }}</div>
          <div class="stat-card__hint">覆盖率 {{ percent(overview?.feedbackRate) }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :md="4">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">点赞数量</div>
          <div class="stat-card__value text-success">👍 {{ overview?.likeCount ?? 0 }}</div>
          <div class="stat-card__hint">检索结果有帮助</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :md="4">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">点踩数量</div>
          <div class="stat-card__value" :class="{ 'text-danger': (overview?.dislikeCount ?? 0) > 0 }">
            👎 {{ overview?.dislikeCount ?? 0 }}
          </div>
          <div class="stat-card__hint">检索结果没帮助</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :md="4">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">整体点赞率</div>
          <div class="stat-card__value">{{ percent(overview?.likeRate) }}</div>
          <div class="stat-card__hint">点赞 /（点赞 + 点踩）</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :md="4">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">异常检索占比</div>
          <div class="stat-card__value" :class="{ 'text-danger': (overview?.abnormalCount ?? 0) > 0 }">
            {{ percent(overview?.abnormalRate) }}
          </div>
          <div class="stat-card__hint">异常 {{ overview?.abnormalCount ?? 0 }} 次</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 日趋势 -->
    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">检索与反馈趋势（按日）</span>
          <span class="text-muted">共 {{ trend.length }} 个数据点 · 区间 {{ rangeLabel }}</span>
        </div>
      </template>
      <MonitorChart
        :option="trendOption"
        height="320px"
        :loading="loading"
        :empty="trend.length === 0"
        empty-text="所选范围内没有检索记录"
      />
    </el-card>

    <!-- 知识库维度 + 失败分布 -->
    <el-row :gutter="16" class="section-row">
      <el-col :xs="24" :md="16">
        <el-card shadow="never" class="section-card section-card--full">
          <template #header>
            <div class="card-header">
              <span class="card-title">知识库维度统计</span>
              <span class="text-muted">点击列头可排序 · 多库检索按命中的每个库各计一次</span>
            </div>
          </template>
          <el-table
            v-loading="loading"
            :data="kbStat"
            empty-text="所选范围内没有知识库统计数据"
            border
            height="320"
          >
            <el-table-column prop="kbName" label="知识库" min-width="180" show-overflow-tooltip />
            <el-table-column prop="totalCount" label="检索次数" width="110" align="right" sortable />
            <el-table-column prop="likeCount" label="点赞" width="90" align="right" sortable />
            <el-table-column prop="dislikeCount" label="点踩" width="90" align="right" sortable />
            <el-table-column label="点赞率" width="110" align="right" sortable sort-by="likeRate">
              <template #default="{ row }">{{ percent(row.likeRate) }}</template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-col>

      <el-col :xs="24" :md="8">
        <el-card shadow="never" class="section-card section-card--full">
          <template #header>
            <div class="card-header">
              <span class="card-title">检索失败统计</span>
              <span class="text-muted">区间 {{ rangeLabel }}</span>
            </div>
          </template>

          <el-descriptions :column="1" border size="small">
            <el-descriptions-item label="检索总次数">{{ failStat?.totalCount ?? 0 }}</el-descriptions-item>
            <el-descriptions-item label="成功">
              <span class="text-success">{{ failStat?.successCount ?? 0 }}</span>
            </el-descriptions-item>
            <el-descriptions-item label="部分失败（partial_fail）">
              <span :class="{ 'text-danger': (failStat?.partialFailCount ?? 0) > 0 }">
                {{ failStat?.partialFailCount ?? 0 }}
              </span>
              <span class="text-muted"> · {{ percent(failStat?.partialFailRate) }}</span>
            </el-descriptions-item>
            <el-descriptions-item label="全部失败（fail）">
              <span :class="{ 'text-danger': (failStat?.failCount ?? 0) > 0 }">
                {{ failStat?.failCount ?? 0 }}
              </span>
              <span class="text-muted"> · {{ percent(failStat?.failRate) }}</span>
            </el-descriptions-item>
            <el-descriptions-item label="失败占比合计">
              <span :class="{ 'text-danger': (failStat?.abnormalRate ?? 0) > 0 }">
                {{ percent(failStat?.abnormalRate) }}
              </span>
            </el-descriptions-item>
          </el-descriptions>

          <MonitorChart
            :option="failPieOption"
            height="180px"
            :loading="loading"
            :empty="!failStat || failStat.totalCount === 0"
            empty-text="所选范围内没有检索记录"
          />
        </el-card>
      </el-col>
    </el-row>
      </el-tab-pane>

      <!-- 【P3-11】失败案例挖掘：筛选检索失败/点踩案例，支持分页预览与 CSV 导出 -->
      <el-tab-pane label="失败案例挖掘" name="failure" lazy>
        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-header">
              <span class="card-title">失败案例筛选</span>
              <span class="text-muted">案例 = 检索失败（fail / partial_fail）或 用户点踩（dislike）</span>
            </div>
          </template>

          <el-form :model="failureQuery" inline label-width="80px">
            <el-form-item label="时间范围">
              <el-date-picker
                v-model="failureRange"
                type="datetimerange"
                range-separator="至"
                start-placeholder="开始时间"
                end-placeholder="结束时间"
                value-format="YYYY-MM-DD HH:mm:ss"
                :disabled-date="disabledFutureDate"
                style="width: 380px"
                @change="handleFailureRangeChange"
              />
            </el-form-item>
            <el-form-item label="知识库">
              <el-select
                v-model="failureQuery.kbIds"
                multiple
                collapse-tags
                collapse-tags-tooltip
                filterable
                clearable
                placeholder="全部"
                style="width: 220px"
              >
                <el-option
                  v-for="kb in knowledgeBases"
                  :key="String(kb.id)"
                  :label="kb.name"
                  :value="kb.id"
                />
              </el-select>
            </el-form-item>
            <el-form-item label="检索状态">
              <el-select v-model="failureQuery.status" clearable placeholder="全部" style="width: 150px">
                <el-option label="全部" :value="''" />
                <el-option label="全部失败（fail）" value="fail" />
                <el-option label="部分失败（partial_fail）" value="partial_fail" />
              </el-select>
            </el-form-item>
            <el-form-item label="反馈类型">
              <el-select v-model="failureQuery.feedbackType" clearable placeholder="全部" style="width: 140px">
                <el-option label="全部" :value="''" />
                <el-option label="👍 点赞" value="like" />
                <el-option label="👎 点踩" value="dislike" />
              </el-select>
            </el-form-item>
            <!-- 【P3-12】标签多选：语义是"任一命中"（勾两个标签查的是并集） -->
            <el-form-item label="标签">
              <el-select
                v-model="failureQuery.labels"
                multiple
                collapse-tags
                collapse-tags-tooltip
                clearable
                placeholder="全部（任一命中）"
                style="width: 260px"
              >
                <el-option
                  v-for="option in labelOptions"
                  :key="option.code"
                  :label="option.label"
                  :value="option.code"
                >
                  <span class="label-option">
                    <span>{{ option.label }}</span>
                    <el-tag v-if="option.derived" size="small" type="info" effect="plain">派生</el-tag>
                  </span>
                  <span class="label-option-desc">{{ option.description }}</span>
                </el-option>
              </el-select>
            </el-form-item>
            <el-form-item label="query">
              <el-input
                v-model="failureQuery.keyword"
                placeholder="关键词模糊匹配"
                clearable
                maxlength="100"
                style="width: 200px"
                @keyup.enter="handleFailureSearch"
              />
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :icon="Search" :loading="failureLoading" @click="handleFailureSearch">
                查询
              </el-button>
              <el-button :icon="Refresh" @click="handleFailureReset">重置</el-button>
              <el-button
                type="success"
                plain
                :icon="Download"
                :loading="failureExporting"
                @click="handleFailureExport"
              >
                导出 CSV
              </el-button>
            </el-form-item>
          </el-form>

          <el-alert
            type="info"
            :closable="false"
            show-icon
            title="导出说明"
            description="单次最多导出 1000 条；数据量大时请缩小时间范围，或增加知识库/状态/反馈类型/关键词筛选条件。导出字段已脱敏（不含文档原文与用户隐私信息）。"
          />
        </el-card>

        <el-card shadow="never" class="section-card">
          <template #header>
            <div class="card-header">
              <span class="card-title">案例列表</span>
              <span class="text-muted">共 {{ failureTotal }} 条 · 按检索时间倒序</span>
            </div>
          </template>

          <el-table
            v-loading="failureLoading"
            :data="failureRows"
            empty-text="所选条件下没有失败案例"
            border
          >
            <el-table-column label="检索时间" width="170" sortable prop="createTime">
              <template #default="{ row }">{{ formatDateTime(row.createTime) }}</template>
            </el-table-column>
            <el-table-column label="query" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">{{ row.queryText }}</template>
            </el-table-column>
            <el-table-column label="知识库" min-width="170">
              <template #default="{ row }">
                <template v-if="row.kbNames && row.kbNames.length">
                  <el-tag
                    v-for="(name, index) in row.kbNames"
                    :key="String(row.kbIds[index])"
                    size="small"
                    effect="plain"
                    class="kb-tag"
                  >
                    {{ name }}
                  </el-tag>
                </template>
                <span v-else class="text-muted">-</span>
              </template>
            </el-table-column>
            <el-table-column label="检索状态" width="120" align="center">
              <template #default="{ row }">
                <el-tag :type="caseStatusTagType(row.status)" size="small" effect="light">
                  {{ caseStatusLabel(row.status) }}
                </el-tag>
              </template>
            </el-table-column>
            <!-- 【P3-12】自动标签：中文名与规则说明都来自后端字典，前端只做渲染 -->
            <el-table-column label="标签" min-width="220">
              <template #default="{ row }">
                <template v-if="row.labels && row.labels.length">
                  <el-tooltip
                    v-for="code in row.labels"
                    :key="code"
                    :content="labelDescription(code)"
                    placement="top"
                  >
                    <el-tag :type="labelTagType(code)" size="small" effect="plain" class="kb-tag">
                      {{ labelName(code) }}
                    </el-tag>
                  </el-tooltip>
                </template>
                <span v-else class="text-muted">-</span>
              </template>
            </el-table-column>
            <el-table-column label="反馈" width="100" align="center">
              <template #default="{ row }">
                <el-tag v-if="row.feedbackType" :type="row.feedbackType === 'dislike' ? 'danger' : 'success'"
                        size="small" effect="light">
                  {{ row.feedbackType === 'dislike' ? '👎 点踩' : '👍 点赞' }}
                </el-tag>
                <span v-else class="text-muted">-</span>
              </template>
            </el-table-column>
            <el-table-column label="评语" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">
                <span :class="{ 'text-muted': !row.feedbackComment }">{{ row.feedbackComment || '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="召回分片" width="110" align="right" sortable prop="chunkCount">
              <template #default="{ row }">{{ row.chunkCount ?? 0 }}</template>
            </el-table-column>
            <el-table-column label="分片摘要" min-width="200" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="mono">{{ row.chunkSummary || '-' }}</span>
              </template>
            </el-table-column>
          </el-table>

          <el-pagination
            class="pager"
            background
            layout="total, sizes, prev, pager, next"
            :total="failureTotal"
            :current-page="failureQuery.current"
            :page-size="failureQuery.size"
            :page-sizes="[10, 20, 50]"
            @current-change="handleFailurePageChange"
            @size-change="handleFailureSizeChange"
          />
        </el-card>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P3-10】RAG 检索质量看板页面。
 *
 * 权限：页面级 `rag:quality:view`（授予 ROLE_ADMIN 与 ROLE_KB_MANAGER）。
 * 数据权限由后端判定：管理员看全量，知识库管理员只看自己可读的知识库范围。
 *
 * 全部接口均为只读统计；页面不提供任何写操作。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Download, Refresh, Search } from '@element-plus/icons-vue'
import { getQualityFailStat, getQualityKbStat, getQualityOverview, getQualityTrend } from '@/api/ragQuality'
import { exportFailureCases, listFailureCaseLabels, pageFailureCases } from '@/api/ragFailureCase'
import { listKnowledgeBases } from '@/api/knowledgebase'
import MonitorChart from '@/components/business/monitor/MonitorChart.vue'
import { formatDateTime } from '@/utils/format'
import type { EChartsOption } from 'echarts'
import type { KnowledgeBase } from '@/types/knowledgebase'
import type { RagCaseLabelOption, RagFailureCaseItem, RagFailureCaseQuery } from '@/types/ragFailureCase'
import type {
  RagQualityFailStat,
  RagQualityKbStat,
  RagQualityOverview,
  RagQualityStatQuery,
  RagQualityTrendPoint
} from '@/types/ragQuality'

/** 后端保护的单次查询最大跨度（天），前端保持一致以免白跑一次请求 */
const MAX_RANGE_DAYS = 90

/** 时间范围快捷选项 */
type RangeKey = '7d' | '30d' | '90d' | 'custom'

const loading = ref(false)
const lastRefreshAt = ref('')
const rangeKey = ref<RangeKey>('7d')
const customRange = ref<[string, string] | null>(null)

/** 当前页签：质量大盘 / 失败案例挖掘（P3-11） */
const activeTab = ref<'overview' | 'failure'>('overview')

// ------------------------------------------------------------------
// 【P3-11】失败案例挖掘状态
// ------------------------------------------------------------------

const failureLoading = ref(false)
const failureExporting = ref(false)
const failureRows = ref<RagFailureCaseItem[]>([])
const failureTotal = ref(0)
const failureRange = ref<[string, string] | null>(null)
const failureLoaded = ref(false)
const knowledgeBases = ref<KnowledgeBase[]>([])
/** 【P3-12】标签字典（后端下发，前端不硬编码中文名） */
const labelOptions = ref<RagCaseLabelOption[]>([])

const failureQuery = reactive<RagFailureCaseQuery>({
  startTime: null,
  endTime: null,
  kbIds: [],
  status: '',
  feedbackType: '',
  labels: [],
  keyword: '',
  current: 1,
  size: 10
})

/** 【P3-12】标签字典索引：code → 字典项（渲染表格标签列用） */
const labelOptionMap = computed<Map<string, RagCaseLabelOption>>(() => {
  const map = new Map<string, RagCaseLabelOption>()
  labelOptions.value.forEach((option) => map.set(option.code, option))
  return map
})

const overview = ref<RagQualityOverview | null>(null)
const trend = ref<RagQualityTrendPoint[]>([])
const kbStat = ref<RagQualityKbStat[]>([])
const failStat = ref<RagQualityFailStat | null>(null)

/** 时间范围标签 */
const rangeLabel = computed(() => {
  const range = currentRange()
  return range.startTime && range.endTime ? `${range.startTime} ~ ${range.endTime}` : '最近 7 天'
})

/**
 * 计算当前选择的时间范围（快捷范围结束时间对齐到分钟，便于后端缓存/复现）
 *
 * @returns 起止时间（自定义且未选满时为 null）
 */
function currentRange(): RagQualityStatQuery {
  if (rangeKey.value === 'custom') {
    const picked = customRange.value
    if (!picked || !picked[0] || !picked[1]) {
      return { startTime: null, endTime: null }
    }
    return { startTime: picked[0], endTime: picked[1] }
  }
  const now = new Date()
  const end = new Date(now.getFullYear(), now.getMonth(), now.getDate(),
    now.getHours(), now.getMinutes(), 0, 0)
  const days = rangeKey.value === '7d' ? 7 : rangeKey.value === '30d' ? 30 : 90
  const start = new Date(end.getTime() - (days - 1) * 86400_000)
  return { startTime: formatToSecond(start), endTime: formatToSecond(end) }
}

/**
 * 格式化为后端要求的 yyyy-MM-dd HH:mm:ss
 *
 * @param date 时间
 * @returns 格式化文本
 */
function formatToSecond(date: Date): string {
  const pad = (value: number): string => String(value).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

/**
 * 禁止选择未来时间（统计只对已发生的检索有意义）
 *
 * @param date 待判断日期
 * @returns true=禁用
 */
function disabledFutureDate(date: Date): boolean {
  return date.getTime() > Date.now()
}

/**
 * 自定义范围变化：超过 90 天时自动收窄并提示（后端仍会二次拦截）
 *
 * @param value 选中的范围
 */
function handleRangeChange(value: [string, string] | null): void {
  if (!value || !value[0] || !value[1]) {
    return
  }
  const start = new Date(value[0].replace(' ', 'T')).getTime()
  const end = new Date(value[1].replace(' ', 'T')).getTime()
  if (!Number.isFinite(start) || !Number.isFinite(end) || end < start) {
    return
  }
  const days = Math.floor((end - start) / 86400_000) + 1
  if (days > MAX_RANGE_DAYS) {
    const clampedEnd = formatToSecond(new Date(start + (MAX_RANGE_DAYS - 1) * 86400_000))
    customRange.value = [value[0], clampedEnd]
    ElMessage.warning(`时间范围最多 ${MAX_RANGE_DAYS} 天，已自动收窄结束时间`)
  }
}

/**
 * 比率展示（null 显示为 —，不显示 NaN）
 *
 * @param rate 比率（0~1）
 * @returns 百分比文本
 */
function percent(rate?: number | null): string {
  if (rate === undefined || rate === null || !Number.isFinite(rate)) {
    return '—'
  }
  return `${(rate * 100).toFixed(1)}%`
}

/** 日趋势折线图（检索次数 / 点赞 / 点踩） */
const trendOption = computed<EChartsOption>(() => {
  const labels = trend.value.map((item) => item.statDate)
  return {
    tooltip: { trigger: 'axis' },
    legend: { top: 0 },
    grid: { left: 48, right: 24, top: 40, bottom: 32 },
    xAxis: { type: 'category', boundaryGap: false, data: labels },
    yAxis: { type: 'value', minInterval: 1 },
    series: [
      {
        type: 'line',
        name: '检索次数',
        smooth: true,
        areaStyle: { opacity: 0.1 },
        itemStyle: { color: '#409EFF' },
        data: trend.value.map((item) => item.totalCount)
      },
      {
        type: 'line',
        name: '点赞',
        smooth: true,
        itemStyle: { color: '#67C23A' },
        data: trend.value.map((item) => item.likeCount)
      },
      {
        type: 'line',
        name: '点踩',
        smooth: true,
        itemStyle: { color: '#F56C6C' },
        data: trend.value.map((item) => item.dislikeCount)
      }
    ]
  }
})

/** 失败分布饼图 */
const failPieOption = computed<EChartsOption>(() => {
  const item = failStat.value
  const data = item
    ? [
        { name: '成功', value: item.successCount, itemStyle: { color: '#67C23A' } },
        { name: '部分失败', value: item.partialFailCount, itemStyle: { color: '#E6A23C' } },
        { name: '全部失败', value: item.failCount, itemStyle: { color: '#F56C6C' } }
      ].filter((entry) => entry.value > 0)
    : []
  return {
    tooltip: { trigger: 'item', formatter: '{b}: {c}' },
    legend: { bottom: 0 },
    series: [
      {
        type: 'pie',
        radius: ['40%', '64%'],
        center: ['50%', '44%'],
        avoidLabelOverlap: true,
        label: { formatter: '{b}\n{c}' },
        data
      }
    ]
  }
})

/**
 * 加载全部统计（四个只读接口并行；任一失败只影响自己那块，不白屏）
 */
async function loadAll(): Promise<void> {
  if (loading.value) {
    return
  }
  const range = currentRange()
  if (!range.startTime || !range.endTime) {
    ElMessage.warning('请先选择完整的时间范围')
    return
  }
  loading.value = true
  try {
    const results = await Promise.allSettled([
      getQualityOverview(range),
      getQualityTrend(range),
      getQualityKbStat(range),
      getQualityFailStat(range)
    ])
    if (results[0].status === 'fulfilled') {
      overview.value = results[0].value
    }
    if (results[1].status === 'fulfilled') {
      trend.value = results[1].value ?? []
    }
    if (results[2].status === 'fulfilled') {
      kbStat.value = results[2].value ?? []
    }
    if (results[3].status === 'fulfilled') {
      failStat.value = results[3].value
    }
    if (results.some((item) => item.status === 'rejected')) {
      ElMessage.warning('部分统计指标加载失败，请稍后重试')
    }
    lastRefreshAt.value = formatDateTime(formatToSecond(new Date()))
  } finally {
    loading.value = false
  }
}

// 快捷范围切换即重新查询
watch(rangeKey, (value) => {
  if (value === 'custom') {
    if (customRange.value?.[0] && customRange.value?.[1]) {
      void loadAll()
    }
    return
  }
  void loadAll()
})

// ==================================================================
// 【P3-11】失败案例挖掘
// ==================================================================

/** 默认时间范围：最近 7 天（与大盘一致，打开页签即有数据） */
function defaultFailureRange(): [string, string] {
  const now = new Date()
  const end = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours(), now.getMinutes(), 0, 0)
  return [formatToSecond(new Date(end.getTime() - 6 * 86400_000)), formatToSecond(end)]
}

/**
 * 自定义时间范围变化：超过 90 天自动收窄并提示（后端仍会二次拦截）
 *
 * @param value 选中的范围
 */
function handleFailureRangeChange(value: [string, string] | null): void {
  if (!value || !value[0] || !value[1]) {
    return
  }
  const start = new Date(value[0].replace(' ', 'T')).getTime()
  const end = new Date(value[1].replace(' ', 'T')).getTime()
  if (!Number.isFinite(start) || !Number.isFinite(end) || end < start) {
    return
  }
  const days = Math.floor((end - start) / 86400_000) + 1
  if (days > MAX_RANGE_DAYS) {
    failureRange.value = [value[0], formatToSecond(new Date(start + (MAX_RANGE_DAYS - 1) * 86400_000))]
    ElMessage.warning(`时间范围最多 ${MAX_RANGE_DAYS} 天，已自动收窄结束时间`)
  }
}

/**
 * 检索状态展示文案
 *
 * @param status 状态
 * @returns 展示文本
 */
function caseStatusLabel(status?: string): string {
  switch (status) {
    case 'fail':
      return '全部失败'
    case 'partial_fail':
      return '部分失败'
    default:
      return '成功'
  }
}

/**
 * 检索状态标签样式
 *
 * @param status 状态
 * @returns Element Plus tag 类型
 */
function caseStatusTagType(status?: string): 'success' | 'warning' | 'danger' {
  switch (status) {
    case 'fail':
      return 'danger'
    case 'partial_fail':
      return 'warning'
    default:
      return 'success'
  }
}

/** 加载知识库下拉（失败不影响筛选，只是没有可选项） */
async function loadKnowledgeBases(): Promise<void> {
  try {
    knowledgeBases.value = await listKnowledgeBases()
  } catch {
    knowledgeBases.value = []
  }
}

/**
 * 【P3-12】加载标签字典
 *
 * <p>失败时静默降级为空字典：筛选框没有可选项，但列表照常展示（标签列回落显示编码）。</p>
 */
async function loadLabelOptions(): Promise<void> {
  try {
    labelOptions.value = await listFailureCaseLabels()
  } catch {
    labelOptions.value = []
  }
}

/**
 * 【P3-12】标签中文名（字典里没有该编码时回落显示编码本身，绝不显示空白）
 *
 * @param code 标签编码
 * @returns 展示文本
 */
function labelName(code: string): string {
  return labelOptionMap.value.get(code)?.label || code
}

/**
 * 【P3-12】标签规则说明（悬浮提示）
 *
 * @param code 标签编码
 * @returns 说明文本
 */
function labelDescription(code: string): string {
  return labelOptionMap.value.get(code)?.description || code
}

/**
 * 【P3-12】标签样式：按"严重程度"着色，未知编码用 info
 *
 * @param code 标签编码
 * @returns Element Plus tag 类型
 */
function labelTagType(code: string): 'success' | 'info' | 'warning' | 'danger' {
  switch (code) {
    case 'no_chunk_retrieved':
      return 'danger'
    case 'rerank_all_filtered':
      return 'warning'
    case 'query_too_long':
      return 'warning'
    case 'user_dislike':
      return 'danger'
    case 'kb_permission_deny':
      return 'info'
    default:
      return 'info'
  }
}

/**
 * 取失败案例筛选参数（时间范围取自本页签自己的选择器）
 *
 * @returns 查询条件
 */
function failureParams(): RagFailureCaseQuery {
  return {
    ...failureQuery,
    startTime: failureRange.value?.[0] ?? null,
    endTime: failureRange.value?.[1] ?? null
  }
}

/** 加载失败案例当前页 */
async function loadFailureCases(): Promise<void> {
  const params = failureParams()
  if (!params.startTime || !params.endTime) {
    ElMessage.warning('请先选择完整的时间范围')
    return
  }
  failureLoading.value = true
  try {
    const page = await pageFailureCases(params)
    failureRows.value = page.records
    failureTotal.value = page.total
  } finally {
    failureLoading.value = false
  }
}

/** 查询（回到第一页） */
function handleFailureSearch(): void {
  failureQuery.current = 1
  void loadFailureCases()
}

/** 重置筛选条件 */
function handleFailureReset(): void {
  failureRange.value = defaultFailureRange()
  failureQuery.kbIds = []
  failureQuery.status = ''
  failureQuery.feedbackType = ''
  failureQuery.labels = []
  failureQuery.keyword = ''
  failureQuery.current = 1
  void loadFailureCases()
}

/**
 * 翻页
 *
 * @param page 目标页码
 */
function handleFailurePageChange(page: number): void {
  failureQuery.current = page
  void loadFailureCases()
}

/**
 * 调整每页条数
 *
 * @param size 每页条数
 */
function handleFailureSizeChange(size: number): void {
  failureQuery.size = size
  failureQuery.current = 1
  void loadFailureCases()
}

/** 导出 CSV（超过 1000 条时后端会返回明确错误提示） */
async function handleFailureExport(): Promise<void> {
  if (failureExporting.value) {
    return
  }
  const params = failureParams()
  if (!params.startTime || !params.endTime) {
    ElMessage.warning('请先选择完整的时间范围')
    return
  }
  failureExporting.value = true
  try {
    await exportFailureCases(params)
    ElMessage.success('导出已开始下载')
  } catch (error) {
    // 下载接口返回的是 Blob，统一响应体里的业务错误需要在这里显式提示
    ElMessage.error((error as Error).message || '导出失败')
  } finally {
    failureExporting.value = false
  }
}

// 首次切到失败案例页签时才加载（lazy，避免打开看板就多发两次请求）
watch(activeTab, (tab) => {
  if (tab !== 'failure' || failureLoaded.value) {
    return
  }
  failureLoaded.value = true
  if (!failureRange.value) {
    failureRange.value = defaultFailureRange()
  }
  void loadKnowledgeBases()
  void loadLabelOptions()
  void loadFailureCases()
})

onMounted(() => {
  void loadAll()
})
</script>

<style scoped>
.rag-quality-view {
  padding: 16px;
}

/* 【P3-10 / P3-11】页签容器 */
.quality-tabs {
  margin-top: -8px;
}

.kb-tag {
  margin-right: 6px;
}

/* 【P3-12】标签下拉项：主行左名称右"派生"标记，次行灰字规则说明 */
.label-option {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.label-option-desc {
  display: block;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.4;
}

.mono {
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}

.section-card {
  margin-bottom: 16px;
}

.section-card--full {
  height: 100%;
}

.section-row {
  margin-bottom: 0;
}

.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}

.toolbar-right {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
}

.toolbar-tip {
  margin-top: 8px;
  font-size: 12px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.card-title {
  font-weight: 600;
}

.stat-card__label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.stat-card__value {
  margin: 6px 0;
  font-size: 24px;
  font-weight: 600;
  line-height: 1.2;
}

.stat-card__hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.text-muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.text-success {
  color: var(--el-color-success);
}

.text-danger {
  color: var(--el-color-danger);
}
</style>
