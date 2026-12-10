<template>
  <!-- 【P2-19】全链路指标看板：仅管理员可见（页面权限 monitor:dashboard:view，见 router/index.ts） -->
  <div class="monitor-dashboard">
    <!-- 工具栏：时间范围 / 自动刷新 / 手动刷新 -->
    <el-card shadow="never" class="section-card">
      <div class="toolbar">
        <el-radio-group v-model="rangeKey" size="default">
          <el-radio-button value="1h">近 1 小时</el-radio-button>
          <el-radio-button value="6h">近 6 小时</el-radio-button>
          <el-radio-button value="24h">近 24 小时</el-radio-button>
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
          style="width: 360px"
        />

        <div class="toolbar-right">
          <el-switch
            v-model="autoRefresh"
            inline-prompt
            active-text="自动"
            inactive-text="手动"
            style="--el-switch-on-color: var(--el-color-success)"
          />
          <span class="text-muted">自动刷新（60s）</span>
          <el-button type="primary" :icon="Refresh" :loading="loading" @click="loadAll(false)">
            刷新
          </el-button>
          <span v-if="lastRefreshAt" class="text-muted">最近刷新：{{ lastRefreshAt }}</span>
        </div>
      </div>

      <div class="toolbar-tip text-muted">
        统计口径：解析/死信按「创建时间」落在所选范围内筛选；后端结果缓存 5 分钟，缓存未命中时实时统计。
      </div>
    </el-card>

    <!-- 降级 / 失败提示：后端不可用时给出明确原因，页面不白屏 -->
    <el-alert
      v-if="staleMessages.length"
      class="section-alert"
      type="warning"
      show-icon
      :closable="false"
      title="部分指标为缓存降级数据（后端实时统计失败）"
      :description="staleMessages.join('；')"
    />
    <el-alert
      v-if="loadFailed"
      class="section-alert"
      type="error"
      show-icon
      :closable="false"
      title="监控指标加载失败"
      description="后端服务或监控接口不可用，请确认后端已启动且当前账号具备 monitor:view 权限；下方展示为空状态占位。"
    />

    <!-- 顶部统计卡片组 -->
    <el-row :gutter="16" class="section-row">
      <el-col :xs="24" :sm="12" :md="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">文档总量</div>
          <div class="stat-card__value">{{ overview ? overview.knowledgeBase.documentAliveTotal : '-' }}</div>
          <div class="stat-card__extra text-muted">
            知识库 {{ overview ? overview.knowledgeBase.total : '-' }} 个 ·
            24h 新增 {{ overview ? overview.knowledgeBase.createdLast24h : '-' }}
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="12" :md="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">解析任务总数</div>
          <div class="stat-card__value">{{ parseTotal }}</div>
          <div class="stat-card__extra text-muted">
            排队 {{ parseStat ? parseStat.queued : '-' }} ·
            运行中 {{ parseStat ? parseStat.running : '-' }} ·
            失败 {{ parseStat ? parseStat.retryableFailed + parseStat.timeout + parseStat.dead : '-' }}
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="12" :md="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">待处理死信</div>
          <div class="stat-card__value" :class="{ 'stat-card__value--warn': pendingDeadLetter > 0 }">
            {{ overview ? pendingDeadLetter : '-' }}
          </div>
          <div class="stat-card__extra text-muted">
            已归档 {{ overview ? overview.vectorDeadLetter.archived : '-' }} ·
            最久等待 {{ overview ? overview.vectorDeadLetter.oldestPendingMinutes : '-' }} 分钟
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="12" :md="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-card__label">组件健康状态</div>
          <div class="stat-card__value">
            <el-tag :type="healthTagType" size="large" effect="dark">
              {{ healthText }}
            </el-tag>
          </div>
          <div class="stat-card__extra text-muted">
            正常 {{ healthUpCount }} / {{ health ? health.components.length : 4 }} ·
            {{ health ? '探测于 ' + health.checkedAt : '尚未探测' }}
          </div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 总览指标区 -->
    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">总览指标</span>
          <div class="card-header__right">
            <el-tag v-if="overviewMeta" :type="overviewMeta.fromCache ? 'info' : 'success'" size="small" effect="plain">
              {{ overviewMeta.fromCache ? '缓存数据' : '实时统计' }}
            </el-tag>
            <span v-if="overviewMeta?.generatedAt" class="text-muted">数据时间：{{ overviewMeta.generatedAt }}</span>
          </div>
        </div>
      </template>

      <EmptyState v-if="!overview" description="暂无总览指标（接口不可用或无数据）" />

      <template v-else>
        <el-alert
          v-if="overview.unavailableSections.length"
          class="section-alert"
          type="warning"
          show-icon
          :closable="false"
          :title="`部分分组不可用：${overview.unavailableSections.join('、')}`"
          description="该分组的表在当前环境不可用，其余分组数据正常。"
        />

        <el-descriptions :column="3" border>
          <el-descriptions-item label="知识库总数">{{ overview.knowledgeBase.total }}</el-descriptions-item>
          <el-descriptions-item label="启用 / 禁用">
            {{ overview.knowledgeBase.enabled }} / {{ overview.knowledgeBase.disabled }}
          </el-descriptions-item>
          <el-descriptions-item label="知识库 24h 新增 / 删除">
            {{ overview.knowledgeBase.createdLast24h }} / {{ overview.knowledgeBase.deletedLast24h }}
          </el-descriptions-item>

          <el-descriptions-item label="存活文档（真值）">
            {{ overview.knowledgeBase.documentAliveTotal }}
          </el-descriptions-item>
          <el-descriptions-item label="计数列之和">
            {{ overview.knowledgeBase.documentCounterTotal }}
          </el-descriptions-item>
          <el-descriptions-item label="计数偏差">
            <el-tag :type="counterDeviation === 0 ? 'success' : 'warning'" size="small" effect="light">
              {{ counterDeviation > 0 ? '+' : '' }}{{ counterDeviation }}
            </el-tag>
          </el-descriptions-item>

          <el-descriptions-item label="解析成功 / 失败 / 死信">
            {{ overview.parseTask.successTotal }} / {{ overview.parseTask.failureTotal }} /
            {{ overview.parseTask.deadTotal }}
          </el-descriptions-item>
          <el-descriptions-item label="解析 24h 成功率">
            {{ percent(overview.parseTask.successRateLast24h) }}
          </el-descriptions-item>
          <el-descriptions-item label="解析平均耗时">
            {{ overview.parseTask.avgDurationMs }} ms
          </el-descriptions-item>

          <el-descriptions-item label="死信待重试 / 归档 / 已成功">
            {{ overview.vectorDeadLetter.pending }} / {{ overview.vectorDeadLetter.archived }} /
            {{ overview.vectorDeadLetter.successTotal }}
          </el-descriptions-item>
          <el-descriptions-item label="死信 24h 重试成功率">
            {{ percent(overview.vectorDeadLetter.retrySuccessRateLast24h) }}
          </el-descriptions-item>
          <el-descriptions-item label="最久待重试">
            {{ overview.vectorDeadLetter.oldestPendingMinutes }} 分钟
          </el-descriptions-item>

          <el-descriptions-item label="最近偏差巡检时间">
            {{ overview.countInspect.lastInspectTime || '无偏差记录' }}
          </el-descriptions-item>
          <el-descriptions-item label="24h 偏差知识库数">
            {{ overview.countInspect.deviationKbLast24h }}
          </el-descriptions-item>
          <el-descriptions-item label="累计偏差记录 / 修复次数">
            {{ overview.countInspect.deviationRecordTotal }} / {{ overview.countInspect.deviationFixCount }}
          </el-descriptions-item>

          <el-descriptions-item label="审计 24h 操作量">{{ overview.audit.operationTotal24h }}</el-descriptions-item>
          <el-descriptions-item label="24h 异常操作">{{ overview.audit.failureTotal24h }}</el-descriptions-item>
          <el-descriptions-item label="24h 活跃操作人">{{ overview.audit.distinctOperator24h }}</el-descriptions-item>
        </el-descriptions>

        <div class="subsection-title">既有 Prometheus 埋点快照（复用 P2-02 指标，不新增埋点）</div>
        <el-table :data="overview.micrometer" size="small" border>
          <el-table-column prop="name" label="指标名" min-width="240" show-overflow-tooltip />
          <el-table-column prop="tags" label="标签" width="200">
            <template #default="{ row }">{{ row.tags || '-' }}</template>
          </el-table-column>
          <el-table-column prop="value" label="当前值" width="140" align="right">
            <template #default="{ row }">{{ row.value ?? '-' }}</template>
          </el-table-column>
          <template #empty>
            <span class="text-muted">暂无埋点样本（相关事件尚未发生）</span>
          </template>
        </el-table>
      </template>
    </el-card>

    <!-- 解析任务指标区 -->
    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">解析任务指标（{{ rangeLabel }}）</span>
          <div class="card-header__right">
            <el-tag v-if="parseMeta" :type="parseMeta.fromCache ? 'info' : 'success'" size="small" effect="plain">
              {{ parseMeta.fromCache ? '缓存数据' : '实时统计' }}
            </el-tag>
            <span v-if="parseStat" class="text-muted">
              成功率 {{ percent(parseStat.successRate) }} · 平均耗时 {{ parseStat.avgDurationMs }} ms
            </span>
          </div>
        </div>
      </template>
      <MonitorChart
        :option="parseBarOption"
        height="300px"
        :loading="loading"
        :empty="!parseStat || parseStat.total === 0"
        empty-text="所选范围内没有解析任务"
      />
    </el-card>

    <!-- 向量死信统计区 -->
    <el-row :gutter="16" class="section-row">
      <el-col :xs="24" :md="10">
        <el-card shadow="never" class="section-card section-card--full">
          <template #header>
            <div class="card-header">
              <span class="card-title">死信状态分布（{{ rangeLabel }}）</span>
              <el-tag v-if="dlMeta?.fromCache" type="info" size="small" effect="plain">缓存数据</el-tag>
            </div>
          </template>
          <MonitorChart
            :option="dlPieOption"
            height="300px"
            :loading="loading"
            :empty="!dlStat || dlStat.total === 0"
            empty-text="所选范围内没有死信记录"
          />
        </el-card>
      </el-col>
      <el-col :xs="24" :md="14">
        <el-card shadow="never" class="section-card section-card--full">
          <template #header>
            <div class="card-header">
              <span class="card-title">死信趋势（按时间桶采样）</span>
              <span class="text-muted">共 {{ trend.length }} 个采样桶</span>
            </div>
          </template>
          <MonitorChart
            :option="dlLineOption"
            height="300px"
            :loading="loading"
            :empty="trend.length === 0"
            empty-text="暂无趋势数据（所选范围内没有死信记录）"
          />
        </el-card>
      </el-col>
    </el-row>

    <!-- 底层组件健康探测 -->
    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">底层组件健康探测</span>
          <span class="text-muted">
            <template v-if="health">
              探测时间：{{ health.checkedAt }} · 总耗时 {{ health.elapsedMs }} ms · 点击卡片查看详情
            </template>
            <template v-else>尚未获取探测结果</template>
          </span>
        </div>
      </template>

      <el-row :gutter="16">
        <el-col v-for="item in healthComponents" :key="item.name" :xs="24" :sm="12" :md="6">
          <div
            class="health-card"
            :class="item.status === 'UP' ? 'health-card--up' : 'health-card--down'"
            @click="openHealthDetail(item)"
          >
            <div class="health-card__head">
              <span class="health-card__name">{{ componentLabel(item.name) }}</span>
              <el-tag :type="item.status === 'UP' ? 'success' : 'danger'" size="small" effect="dark">
                {{ item.status === 'UP' ? '正常' : '异常' }}
              </el-tag>
            </div>
            <div class="health-card__meta">耗时 {{ item.latencyMs }} ms</div>
            <div class="health-card__detail" :title="item.detail || item.error || ''">
              {{ item.detail || item.error || '-' }}
            </div>
          </div>
        </el-col>
        <el-col v-if="!healthComponents.length" :span="24">
          <EmptyState description="尚未获取组件探测结果（接口不可用）" />
        </el-col>
      </el-row>
    </el-card>

    <!-- 【P3-01】检索链路指标（RAG 检索可观测） -->
    <el-card shadow="never" class="section-card">
      <template #header>
        <div class="card-header">
          <span class="card-title">检索链路指标（RAG）</span>
          <span class="text-muted">
            <template v-if="retrievalStat">
              近 {{ Math.round(retrievalStat.windowSeconds / 60) }} 分钟窗口 ·
              最近检索：{{ retrievalStat.lastRetrievalTime || '暂无' }}
            </template>
            <template v-else>尚未获取检索指标</template>
          </span>
        </div>
      </template>

      <el-row :gutter="16" class="section-row">
        <el-col :xs="12" :sm="8" :md="4">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">检索 QPS</div>
            <div class="stat-card__value">{{ retrievalStat?.qps ?? 0 }}</div>
            <div class="stat-card__hint">窗口内 {{ retrievalStat?.windowRetrievalCount ?? 0 }} 次</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">平均总耗时</div>
            <div class="stat-card__value">{{ retrievalStat?.avgElapsedMs ?? 0 }}<span class="unit">ms</span></div>
            <div class="stat-card__hint">最大 {{ retrievalStat?.maxElapsedMs ?? 0 }} ms</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">权限拦截</div>
            <div class="stat-card__value" :class="{ 'text-danger': (retrievalStat?.windowDeniedCount ?? 0) > 0 }">
              {{ retrievalStat?.windowDeniedCount ?? 0 }}
            </div>
            <div class="stat-card__hint">累计 {{ retrievalStat?.totalDeniedCount ?? 0 }} 次</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">召回 / 剔除分片</div>
            <div class="stat-card__value">
              {{ retrievalStat?.windowRecalledChunks ?? 0 }}<span class="unit">/{{ retrievalStat?.windowFilteredChunks ?? 0 }}</span>
            </div>
            <div class="stat-card__hint">平均每次召回 {{ retrievalStat?.avgRecalledChunks ?? 0 }} 条</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">送入 LLM 片段</div>
            <div class="stat-card__value">{{ retrievalStat?.windowContextChunks ?? 0 }}</div>
            <div class="stat-card__hint">平均每次 {{ retrievalStat?.avgContextChunks ?? 0 }} 条</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="4">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">向量异常 / 空结果</div>
            <div class="stat-card__value">
              {{ retrievalStat?.windowVectorErrorCount ?? 0 }}<span class="unit">/{{ retrievalStat?.windowEmptyCount ?? 0 }}</span>
            </div>
            <div class="stat-card__hint">累计检索 {{ retrievalStat?.totalRetrievalCount ?? 0 }} 次</div>
          </el-card>
        </el-col>
      </el-row>

      <el-descriptions :column="4" border size="small" class="retrieval-stage">
        <el-descriptions-item label="向量召回耗时">{{ retrievalStat?.avgVectorMs ?? 0 }} ms</el-descriptions-item>
        <el-descriptions-item label="重排耗时">{{ retrievalStat?.avgRerankMs ?? 0 }} ms</el-descriptions-item>
        <el-descriptions-item label="权限过滤耗时">{{ retrievalStat?.avgPermissionMs ?? 0 }} ms</el-descriptions-item>
        <el-descriptions-item label="统计口径">{{ retrievalStat?.source || '-' }}</el-descriptions-item>
      </el-descriptions>

      <!-- 【P3-06】向量调用熔断与重试统计 -->
      <el-row :gutter="16" class="section-row cache-row">
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">向量调用总次数</div>
            <div class="stat-card__value">
              {{ (retrievalStat?.totalVectorSuccess ?? 0) + (retrievalStat?.totalVectorFail ?? 0) }}
            </div>
            <div class="stat-card__hint">
              成功 {{ retrievalStat?.totalVectorSuccess ?? 0 }} · 失败 {{ retrievalStat?.totalVectorFail ?? 0 }}
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">重试次数</div>
            <div class="stat-card__value">{{ retrievalStat?.totalVectorRetry ?? 0 }}</div>
            <div class="stat-card__hint">窗口重试 {{ retrievalStat?.windowVectorRetry ?? 0 }} 次（指数退避）</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">熔断触发次数</div>
            <div class="stat-card__value" :class="{ 'text-danger': (retrievalStat?.totalCircuitOpen ?? 0) > 0 }">
              {{ retrievalStat?.totalCircuitOpen ?? 0 }}
            </div>
            <div class="stat-card__hint">窗口快速失败 {{ retrievalStat?.windowCircuitOpen ?? 0 }} 次</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">向量调用失败率</div>
            <div class="stat-card__value" :class="{ 'text-danger': (retrievalStat?.vectorFailRate ?? 0) > 0 }">
              {{ ((retrievalStat?.vectorFailRate ?? 0) * 100).toFixed(1) }}<span class="unit">%</span>
            </div>
            <div class="stat-card__hint">失败 / (成功 + 失败)</div>
          </el-card>
        </el-col>
      </el-row>

      <!-- 【P3-05】上下文裁剪统计（触发次数 / 丢弃分片 / 平均保留 token / 失败率） -->
      <el-row :gutter="16" class="section-row cache-row">
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">裁剪触发次数</div>
            <div class="stat-card__value">{{ retrievalStat?.totalTruncateSuccess ?? 0 }}</div>
            <div class="stat-card__hint">
              失败 {{ retrievalStat?.totalTruncateFail ?? 0 }} · 跳过 {{ retrievalStat?.totalTruncateSkip ?? 0 }}
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">丢弃分片总数</div>
            <div class="stat-card__value">{{ retrievalStat?.totalDroppedChunks ?? 0 }}</div>
            <div class="stat-card__hint">窗口丢弃 {{ retrievalStat?.windowDroppedChunks ?? 0 }} 个</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">平均保留 token</div>
            <div class="stat-card__value">{{ retrievalStat?.totalAvgKeepTokens ?? 0 }}</div>
            <div class="stat-card__hint">窗口平均 {{ retrievalStat?.avgKeepTokens ?? 0 }}</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">裁剪失败率</div>
            <div class="stat-card__value" :class="{ 'text-danger': (retrievalStat?.truncateFailRate ?? 0) > 0 }">
              {{ ((retrievalStat?.truncateFailRate ?? 0) * 100).toFixed(1) }}<span class="unit">%</span>
            </div>
            <div class="stat-card__hint">失败时自动透传全部分片</div>
          </el-card>
        </el-col>
      </el-row>

      <!-- 【P3-04】查询改写统计（调用次数 / 失败率 / 平均耗时 / 平均子查询数） -->
      <el-row :gutter="16" class="section-row cache-row">
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">改写调用次数</div>
            <div class="stat-card__value">
              {{ (retrievalStat?.totalRewriteSuccess ?? 0) + (retrievalStat?.totalRewriteFail ?? 0) }}
            </div>
            <div class="stat-card__hint">
              成功 {{ retrievalStat?.totalRewriteSuccess ?? 0 }} · 跳过 {{ retrievalStat?.totalRewriteSkip ?? 0 }}
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">改写失败率</div>
            <div class="stat-card__value" :class="{ 'text-danger': (retrievalStat?.rewriteFailRate ?? 0) > 0 }">
              {{ ((retrievalStat?.rewriteFailRate ?? 0) * 100).toFixed(1) }}<span class="unit">%</span>
            </div>
            <div class="stat-card__hint">窗口失败 {{ retrievalStat?.windowRewriteFail ?? 0 }} 次（失败自动降级）</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">改写平均耗时</div>
            <div class="stat-card__value">{{ retrievalStat?.avgRewriteMs ?? 0 }}<span class="unit">ms</span></div>
            <div class="stat-card__hint">窗口成功 {{ retrievalStat?.windowRewriteSuccess ?? 0 }} 次</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="6" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">平均子查询数量</div>
            <div class="stat-card__value">{{ retrievalStat?.avgRewriteQueryCount ?? 0 }}</div>
            <div class="stat-card__hint">简单策略为 1 条；multi/decompose 最多 N 条</div>
          </el-card>
        </el-col>
      </el-row>

      <!-- 【P3-03】重排统计（调用次数 / 失败率 / 平均耗时） -->
      <el-row :gutter="16" class="section-row cache-row">
        <el-col :xs="12" :sm="8" :md="8">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">重排调用次数</div>
            <div class="stat-card__value">
              {{ (retrievalStat?.totalRerankSuccess ?? 0) + (retrievalStat?.totalRerankFail ?? 0) }}
            </div>
            <div class="stat-card__hint">
              成功 {{ retrievalStat?.totalRerankSuccess ?? 0 }} · 跳过 {{ retrievalStat?.totalRerankSkip ?? 0 }}
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="8">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">重排失败率</div>
            <div class="stat-card__value" :class="{ 'text-danger': (retrievalStat?.rerankFailRate ?? 0) > 0 }">
              {{ ((retrievalStat?.rerankFailRate ?? 0) * 100).toFixed(1) }}<span class="unit">%</span>
            </div>
            <div class="stat-card__hint">窗口失败 {{ retrievalStat?.windowRerankFail ?? 0 }} 次（失败自动降级）</div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="8">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">重排平均耗时</div>
            <div class="stat-card__value">{{ retrievalStat?.avgRerankCallMs ?? 0 }}<span class="unit">ms</span></div>
            <div class="stat-card__hint">窗口成功 {{ retrievalStat?.windowRerankSuccess ?? 0 }} 次</div>
          </el-card>
        </el-col>
      </el-row>

      <!-- 【P3-02】检索缓存统计（命中率 / 命中次数 / 淘汰与条目数） -->
      <el-row :gutter="16" class="section-row cache-row">
        <el-col :xs="12" :sm="8" :md="8">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">缓存命中率</div>
            <div class="stat-card__value">
              {{ ((retrievalStat?.cacheHitRate ?? 0) * 100).toFixed(1) }}<span class="unit">%</span>
            </div>
            <div class="stat-card__hint">
              窗口命中 {{ retrievalStat?.windowCacheHit ?? 0 }} / 未命中 {{ retrievalStat?.windowCacheMiss ?? 0 }}
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="8">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">缓存命中次数</div>
            <div class="stat-card__value">{{ retrievalStat?.totalCacheHit ?? 0 }}</div>
            <div class="stat-card__hint">
              未命中 {{ retrievalStat?.totalCacheMiss ?? 0 }} · 跳过 {{ retrievalStat?.totalCacheSkip ?? 0 }}
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="8" :md="8">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">缓存淘汰 / 当前条目</div>
            <div class="stat-card__value">
              {{ retrievalStat?.totalCacheEvict ?? 0 }}<span class="unit">/{{ retrievalStat?.cacheEntryCount ?? 0 }}</span>
            </div>
            <div class="stat-card__hint">含容量淘汰与内容变更失效</div>
          </el-card>
        </el-col>
      </el-row>

      <!-- 【P3-07】多知识库并行检索统计（请求总量 / partial_fail 占比 / 子任务 P95 / 子任务超时） -->
      <el-row :gutter="16" class="section-row cache-row">
        <el-col :xs="12" :sm="12" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">多库并行请求总量</div>
            <div class="stat-card__value">{{ retrievalStat?.totalParallelTotal ?? 0 }}</div>
            <div class="stat-card__hint">
              窗口 {{ retrievalStat?.windowParallelTotal ?? 0 }} 次 ·
              窗口并行子任务 {{ retrievalStat?.windowParallelTasks ?? 0 }} 个
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="12" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">partial_fail 占比</div>
            <div
              class="stat-card__value"
              :class="{ 'text-danger': (retrievalStat?.parallelPartialFailRate ?? 0) > 0 }"
            >
              {{ ((retrievalStat?.parallelPartialFailRate ?? 0) * 100).toFixed(1) }}<span class="unit">%</span>
            </div>
            <div class="stat-card__hint">
              窗口部分失败 {{ retrievalStat?.windowParallelPartialFail ?? 0 }} 次 ·
              累计 {{ ((retrievalStat?.totalParallelPartialFailRate ?? 0) * 100).toFixed(1) }}%
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="12" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">子任务 P95 耗时</div>
            <div class="stat-card__value">
              {{ retrievalStat?.parallelTaskP95Ms ?? 0 }}<span class="unit">ms</span>
            </div>
            <div class="stat-card__hint">
              并行检索平均总耗时 {{ retrievalStat?.avgParallelMs ?? 0 }} ms
            </div>
          </el-card>
        </el-col>
        <el-col :xs="12" :sm="12" :md="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-card__label">子任务超时统计</div>
            <div
              class="stat-card__value"
              :class="{ 'text-danger': (retrievalStat?.totalParallelTaskTimeout ?? 0) > 0 }"
            >
              {{ retrievalStat?.totalParallelTaskTimeout ?? 0 }}
            </div>
            <div class="stat-card__hint">
              窗口超时 {{ retrievalStat?.windowParallelTaskTimeout ?? 0 }} 次 ·
              全部成功 {{ retrievalStat?.totalParallelSuccess ?? 0 }} 次
            </div>
          </el-card>
        </el-col>
      </el-row>

      <div v-if="retrievalStat?.exposedMetrics?.length" class="retrieval-metrics">
        <span class="text-muted">Prometheus 指标：</span>
        <el-tag v-for="name in retrievalStat.exposedMetrics" :key="name" size="small" effect="plain" class="metric-tag">
          {{ name }}
        </el-tag>
      </div>
    </el-card>

    <!-- 组件探测详情 -->
    <el-dialog v-model="healthDialogVisible" :title="`组件探测详情 - ${componentLabel(activeComponent?.name)}`" width="620px">
      <el-descriptions v-if="activeComponent" :column="1" border>
        <el-descriptions-item label="组件">{{ componentLabel(activeComponent.name) }}（{{ activeComponent.name }}）</el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="activeComponent.status === 'UP' ? 'success' : 'danger'" size="small" effect="dark">
            {{ activeComponent.status === 'UP' ? '正常' : '异常' }}
          </el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="探测耗时">{{ activeComponent.latencyMs }} ms</el-descriptions-item>
        <el-descriptions-item label="探测详情">{{ activeComponent.detail || '-' }}</el-descriptions-item>
        <el-descriptions-item label="错误信息">
          <span :class="{ 'text-danger': Boolean(activeComponent.error) }">{{ activeComponent.error || '-' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="探测时间">{{ health?.checkedAt || '-' }}</el-descriptions-item>
        <el-descriptions-item label="整体状态">
          {{ health?.status || '-' }}（本轮探测总耗时 {{ health?.elapsedMs ?? '-' }} ms）
        </el-descriptions-item>
      </el-descriptions>
      <template #footer>
        <el-button @click="healthDialogVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-19】全链路指标看板页面（RuoYi-Vue 风格）
 *
 * 权限标识：`monitor:dashboard:view`（页面/菜单，仅 ROLE_ADMIN）；
 * 页面内调用的 P2-18 指标接口另有 `monitor:view` 要求（同样只授予管理员）。
 *
 * 页面能力：
 *  1. 顶部统计卡片：文档总量、解析任务总数、待处理死信、组件健康状态；
 *  2. 总览指标区：知识库/解析/死信/巡检/审计 五组口径 + 既有 Prometheus 埋点快照；
 *  3. 解析任务图表：成功/失败/排队/运行/超时/死信 柱状图；
 *  4. 死信统计：状态分布饼图 + 按时间桶采样的趋势折线图；
 *  5. 组件健康：MySQL/Redis/MinIO/Milvus 状态卡片（异常标红）+ 点击查看探测详情；
 *  6. 交互：时间范围（近 1h/6h/24h/自定义）、自动刷新（默认关闭，开启后 60s 轮询）、手动刷新。
 *
 * 轮询与清理：定时器句柄保存在模块作用域变量中，`onBeforeUnmount` 统一清理；
 * 图表实例的销毁由 `MonitorChart` 自身负责（卸载时 dispose + 移除监听），
 * 因此离开页面不会留下定时器、事件监听或 canvas。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { getDlStat, getHealthCheck, getMonitorOverview, getParseStat, getRetrievalStat } from '@/api/monitor'
import MonitorChart from '@/components/business/monitor/MonitorChart.vue'
import EmptyState from '@/components/base/EmptyState.vue'
import type { EChartsOption } from 'echarts'
import type {
  ComponentHealth,
  DlStat,
  DlTrendPoint,
  HealthCheck,
  MonitorCacheMeta,
  MonitorOverview,
  MonitorRangeKey,
  ParseStat,
  RetrievalStat
} from '@/types/monitor'

/** 自动刷新间隔：60 秒（需求约定） */
const AUTO_REFRESH_MS = 60_000

/** 死信趋势采样桶数量：桶太少看不出趋势，桶太多会把后端打成一串小查询 */
const TREND_BUCKETS = 12

const loading = ref(false)
const lastRefreshAt = ref('')
const loadFailed = ref(false)

const rangeKey = ref<MonitorRangeKey>('24h')
const customRange = ref<[string, string] | null>(null)
const autoRefresh = ref(false)

const overview = ref<MonitorOverview | null>(null)
const overviewMeta = ref<MonitorCacheMeta | null>(null)
const parseStat = ref<ParseStat | null>(null)
const parseMeta = ref<MonitorCacheMeta | null>(null)
const dlStat = ref<DlStat | null>(null)
const dlMeta = ref<MonitorCacheMeta | null>(null)
const trend = ref<DlTrendPoint[]>([])
const health = ref<HealthCheck | null>(null)

/** 【P3-01】检索链路指标（近 5 分钟窗口 + 进程累计，后端不加缓存） */
const retrievalStat = ref<RetrievalStat | null>(null)

const healthDialogVisible = ref(false)
const activeComponent = ref<ComponentHealth | null>(null)

/** 自动刷新定时器（onBeforeUnmount 必须清理，否则页面销毁后仍在轮询） */
let autoRefreshTimer: ReturnType<typeof setInterval> | undefined

// ==================================================================
// 派生数据
// ==================================================================

/** 解析任务总数（排队 + 运行 + 成功 + 失败） */
const parseTotal = computed(() => {
  if (!parseStat.value) {
    return '-'
  }
  const item = parseStat.value
  return item.queued + item.running + item.success + item.retryableFailed + item.timeout + item.dead
})

/** 待处理死信（优先取总览口径，未加载时取范围统计） */
const pendingDeadLetter = computed(() => overview.value?.vectorDeadLetter.pending ?? 0)

/** 计数偏差 = 计数列之和 − 存活文档真值 */
const counterDeviation = computed(() => {
  if (!overview.value) {
    return 0
  }
  return overview.value.knowledgeBase.documentCounterTotal - overview.value.knowledgeBase.documentAliveTotal
})

/** 组件列表（未加载时给出四个占位，避免网格塌陷） */
const healthComponents = computed<ComponentHealth[]>(() => health.value?.components ?? [])

const healthUpCount = computed(() => healthComponents.value.filter((item) => item.status === 'UP').length)

/** 健康文案：全部正常 → 正常；任一异常 → 异常 */
const healthText = computed(() => {
  if (!health.value) {
    return '未知'
  }
  return health.value.status === 'UP' ? '正常' : '异常'
})

const healthTagType = computed<'success' | 'danger' | 'info'>(() => {
  if (!health.value) {
    return 'info'
  }
  return health.value.status === 'UP' ? 'success' : 'danger'
})

/** 降级提示（后端实时统计失败时返回旧数据，这里如实展示原因） */
const staleMessages = computed(() => {
  const messages: string[] = []
  const push = (name: string, meta: MonitorCacheMeta | null): void => {
    if (meta?.stale) {
      messages.push(`${name}：${meta.degradedReason || '实时统计失败，已返回上次成功结果'}`)
    }
  }
  push('总览', overviewMeta.value)
  push('解析统计', parseMeta.value)
  push('死信统计', dlMeta.value)
  return messages
})

/** 时间范围标签（用于卡片标题） */
const rangeLabel = computed(() => {
  switch (rangeKey.value) {
    case '1h':
      return '近 1 小时'
    case '6h':
      return '近 6 小时'
    case 'custom':
      return customRange.value ? `${customRange.value[0]} ~ ${customRange.value[1]}` : '自定义范围'
    default:
      return '近 24 小时'
  }
})

// ==================================================================
// 图表配置
// ==================================================================

/** 解析任务状态柱状图 */
const parseBarOption = computed<EChartsOption>(() => {
  const item = parseStat.value
  const categories = ['成功', '失败(待重试)', '超时', '死信', '排队中', '运行中']
  const values = item
    ? [item.success, item.retryableFailed, item.timeout, item.dead, item.queued, item.running]
    : []
  const colors = ['#67C23A', '#E6A23C', '#F56C6C', '#909399', '#409EFF', '#79BBFF']
  return {
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    grid: { left: 48, right: 24, top: 32, bottom: 32 },
    xAxis: { type: 'category', data: categories, axisLabel: { interval: 0 } },
    yAxis: { type: 'value', minInterval: 1 },
    series: [
      {
        type: 'bar',
        name: '任务数',
        barWidth: '46%',
        data: values.map((value, index) => ({ value, itemStyle: { color: colors[index] } })),
        label: { show: true, position: 'top' }
      }
    ]
  }
})

/** 死信状态分布饼图 */
const dlPieOption = computed<EChartsOption>(() => {
  const item = dlStat.value
  const data = item
    ? [
        { name: '待重试', value: item.pending, itemStyle: { color: '#E6A23C' } },
        { name: '已成功', value: item.success, itemStyle: { color: '#67C23A' } },
        { name: '已归档', value: item.archived, itemStyle: { color: '#F56C6C' } }
      ]
    : []
  return {
    tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
    legend: { bottom: 0 },
    series: [
      {
        type: 'pie',
        radius: ['42%', '68%'],
        center: ['50%', '46%'],
        avoidLabelOverlap: true,
        label: { formatter: '{b}\n{c}' },
        data
      }
    ]
  }
})

/** 死信趋势折线图（按时间桶采样） */
const dlLineOption = computed<EChartsOption>(() => {
  const labels = trend.value.map((point) => point.label)
  return {
    tooltip: { trigger: 'axis' },
    legend: { top: 0 },
    grid: { left: 48, right: 24, top: 40, bottom: 32 },
    xAxis: { type: 'category', boundaryGap: false, data: labels },
    yAxis: { type: 'value', minInterval: 1 },
    series: [
      {
        type: 'line',
        name: '新增死信',
        smooth: true,
        areaStyle: { opacity: 0.12 },
        itemStyle: { color: '#F56C6C' },
        data: trend.value.map((point) => point.total)
      },
      {
        type: 'line',
        name: '补偿成功',
        smooth: true,
        areaStyle: { opacity: 0.12 },
        itemStyle: { color: '#67C23A' },
        data: trend.value.map((point) => point.success)
      }
    ]
  }
})

// ==================================================================
// 数据加载
// ==================================================================

/**
 * 计算当前选择的时间范围
 *
 * <p><b>为什么快捷范围要按分钟取整</b>：后端把"时间范围"作为缓存 key 的一部分（参数哈希），
 * 若直接把 {@code new Date()} 的秒级时间发过去，每次刷新都会得到不同的 key，
 * 5 分钟缓存**永远命中不了**——表现为"每次刷新都在实时全表统计"。
 * 因此这里把结束时间对齐到分钟，同一分钟内多次刷新复用同一份缓存。</p>
 *
 * @returns 后端要求的 yyyy-MM-dd HH:mm:ss 起止时间（自定义且未选满时为 null）
 */
function currentRange(): { startTime: string | null; endTime: string | null } {
  if (rangeKey.value === 'custom') {
    const picked = customRange.value
    if (!picked || !picked[0] || !picked[1]) {
      return { startTime: null, endTime: null }
    }
    return { startTime: picked[0], endTime: picked[1] }
  }
  const now = new Date()
  // 秒与毫秒清零：让"近 N 小时"在同一分钟内得到稳定的缓存 key
  const end = new Date(now.getFullYear(), now.getMonth(), now.getDate(),
    now.getHours(), now.getMinutes(), 0, 0)
  const hours = rangeKey.value === '1h' ? 1 : rangeKey.value === '6h' ? 6 : 24
  const start = new Date(end.getTime() - hours * 3600_000)
  return { startTime: formatDateTime(start), endTime: formatDateTime(end) }
}

/**
 * 格式化本地时间为 yyyy-MM-dd HH:mm:ss（与后端 @DateTimeFormat 一致）
 *
 * @param date 时间
 * @returns 格式化文本
 */
function formatDateTime(date: Date): string {
  const pad = (value: number): string => String(value).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

/**
 * 加载总览指标（含降级元信息）
 */
async function loadOverview(): Promise<void> {
  const response = await getMonitorOverview()
  overview.value = response.data
  overviewMeta.value = response.meta
}

/**
 * 加载所选范围内的解析统计与死信统计（并重建趋势）
 */
async function loadStats(): Promise<void> {
  const range = currentRange()
  const [parseResponse, dlResponse] = await Promise.all([getParseStat(range), getDlStat(range)])
  parseStat.value = parseResponse.data
  parseMeta.value = parseResponse.meta
  dlStat.value = dlResponse.data
  dlMeta.value = dlResponse.meta
  await loadTrend(range)
}

/**
 * 加载死信趋势：把所选范围切成 N 个桶，逐桶调用既有统计接口
 *
 * <p><b>为什么在前端切桶</b>：P2-18 后端只提供"按范围聚合"的统计接口，没有趋势接口；
 * 需求又明确要求"死信趋势折线图"，且本次约束不允许改后端。因此用<b>既有接口 + 前端切桶</b>
 * 得到真实趋势：每桶一次请求（12 次，且都有 5 分钟缓存），既不新增后端能力，
 * 也不把整段时间的统计降级成"会话内采样"这种伪趋势。</p>
 *
 * @param range 时间范围
 */
async function loadTrend(range: { startTime: string | null; endTime: string | null }): Promise<void> {
  if (!range.startTime || !range.endTime) {
    trend.value = []
    return
  }
  const start = new Date(range.startTime.replace(' ', 'T')).getTime()
  const end = new Date(range.endTime.replace(' ', 'T')).getTime()
  if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start) {
    trend.value = []
    return
  }
  const step = (end - start) / TREND_BUCKETS
  const tasks: Array<Promise<DlTrendPoint>> = []
  for (let index = 0; index < TREND_BUCKETS; index += 1) {
    const bucketStart = new Date(start + index * step)
    const bucketEnd = new Date(start + (index + 1) * step - 1000)
    tasks.push(
      getDlStat({
        startTime: formatDateTime(bucketStart),
        endTime: formatDateTime(bucketEnd)
      }).then((response) => ({
        label: formatBucketLabel(bucketStart, step),
        total: response.data.total,
        success: response.data.success
      }))
    )
  }
  const settled = await Promise.allSettled(tasks)
  trend.value = settled
    .filter((item): item is PromiseFulfilledResult<DlTrendPoint> => item.status === 'fulfilled')
    .map((item) => item.value)
}

/**
 * 桶标签：跨度 ≥ 1 天显示"月-日 时:分"，否则显示"时:分"
 *
 * @param bucketStart 桶起点
 * @param stepMs      桶跨度（毫秒）
 * @returns 标签
 */
function formatBucketLabel(bucketStart: Date, stepMs: number): string {
  const pad = (value: number): string => String(value).padStart(2, '0')
  const time = `${pad(bucketStart.getHours())}:${pad(bucketStart.getMinutes())}`
  if (stepMs >= 24 * 3600_000) {
    return `${pad(bucketStart.getMonth() + 1)}-${pad(bucketStart.getDate())}`
  }
  return time
}

/**
 * 加载组件健康状态
 */
async function loadHealth(): Promise<void> {
  health.value = await getHealthCheck()
}

/**
 * 【P3-01】加载检索链路指标（QPS / 各阶段耗时 / 权限拦截 / 分片统计）
 *
 * <p>与其它模块独立：接口异常时只把本模块留空态，不影响看板其余区域。</p>
 */
async function loadRetrievalStat(): Promise<void> {
  retrievalStat.value = await getRetrievalStat()
}

/**
 * 全量加载
 *
 * <p>三个部分彼此独立：任一部分失败只影响它自己的区域（并置空态/错误条），
 * 不会让整页白屏——这正是"接口异常时友好提示"的落点。</p>
 *
 * @param silent 静默刷新（自动轮询用，不切换 loading、不闪屏）
 */
async function loadAll(silent = false): Promise<void> {
  if (!silent) {
    loading.value = true
  }
  // 【P3-01】检索指标与其它模块并列加载，互不影响
  const results = await Promise.allSettled([loadOverview(), loadStats(), loadHealth(), loadRetrievalStat()])
  loadFailed.value = results.some((item) => item.status === 'rejected')
  lastRefreshAt.value = formatDateTime(new Date())
  if (!silent) {
    loading.value = false
  }
}

// ==================================================================
// 交互
// ==================================================================

/**
 * 打开组件探测详情
 *
 * @param component 组件结果
 */
function openHealthDetail(component: ComponentHealth): void {
  activeComponent.value = component
  healthDialogVisible.value = true
}

/**
 * 组件名中文展示
 *
 * @param name 后端组件名
 * @returns 展示名
 */
function componentLabel(name?: string): string {
  switch (name) {
    case 'MYSQL':
      return 'MySQL'
    case 'REDIS':
      return 'Redis'
    case 'MINIO':
      return 'MinIO'
    case 'MILVUS':
      return 'Milvus'
    default:
      return name || '-'
  }
}

/**
 * 比率转百分比文本
 *
 * @param value 比率（0~1）
 * @returns 百分比文本
 */
function percent(value: number): string {
  if (!Number.isFinite(value)) {
    return '0%'
  }
  return `${(value * 100).toFixed(2)}%`
}

/** 停止自动刷新 */
function stopAutoRefresh(): void {
  if (autoRefreshTimer) {
    clearInterval(autoRefreshTimer)
    autoRefreshTimer = undefined
  }
}

// 时间范围变化：只重取与范围相关的统计（总览与健康状态与范围无关）
watch(rangeKey, () => {
  if (rangeKey.value === 'custom') {
    // 自定义范围需等用户选完起止时间再请求
    if (customRange.value?.[0] && customRange.value?.[1]) {
      void loadStats().catch(() => undefined)
    }
    return
  }
  void loadStats().catch(() => undefined)
})

watch(customRange, (value) => {
  if (rangeKey.value === 'custom' && value?.[0] && value?.[1]) {
    void loadStats().catch(() => undefined)
  }
})

// 自动刷新开关：默认关闭；开启后每 60 秒静默拉取全部指标
watch(autoRefresh, (enabled) => {
  stopAutoRefresh()
  if (enabled) {
    autoRefreshTimer = setInterval(() => {
      void loadAll(true)
    }, AUTO_REFRESH_MS)
  }
})

onMounted(() => {
  void loadAll(false)
})

onBeforeUnmount(() => {
  // 页面销毁必须停止轮询，否则切走后仍在后台请求（内存泄漏 + 无谓流量）
  stopAutoRefresh()
})
</script>

<style scoped>
.monitor-dashboard {
  padding: 16px;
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

.section-alert {
  margin-bottom: 12px;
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

.card-header__right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.card-title {
  font-weight: 600;
}

.subsection-title {
  margin: 16px 0 8px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.stat-card__label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.stat-card__value {
  margin: 6px 0;
  font-size: 26px;
  font-weight: 600;
  line-height: 1.2;
}

.stat-card__value--warn {
  color: var(--el-color-warning);
}

.stat-card__extra {
  font-size: 12px;
}

.health-card {
  border: 1px solid var(--el-border-color);
  border-radius: 6px;
  padding: 12px;
  margin-bottom: 12px;
  cursor: pointer;
  transition: box-shadow 0.2s ease, transform 0.2s ease;
}

.health-card:hover {
  box-shadow: var(--el-box-shadow-light);
  transform: translateY(-1px);
}

.health-card--up {
  border-left: 4px solid var(--el-color-success);
}

.health-card--down {
  border-left: 4px solid var(--el-color-danger);
  background: var(--el-color-danger-light-9);
}

.health-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.health-card__name {
  font-weight: 600;
}

.health-card__meta {
  margin-top: 6px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.health-card__detail {
  margin-top: 4px;
  font-size: 12px;
  color: var(--el-text-color-regular);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.text-muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.text-danger {
  color: var(--el-color-danger);
}
.retrieval-stage {
  margin-top: 16px;
}

.cache-row {
  margin-top: 16px;
}

.retrieval-metrics {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 12px;
}

.metric-tag {
  font-family: Consolas, Monaco, monospace;
}

.stat-card__value .unit {
  margin-left: 4px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

</style>
