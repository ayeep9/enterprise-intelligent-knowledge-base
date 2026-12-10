<template>
  <div v-loading="loading" class="monitor-chart" :style="{ height }">
    <!-- 空状态：后端无数据时给占位，而不是白屏 -->
    <EmptyState v-if="empty" :description="emptyText" />
    <div v-else ref="containerRef" class="monitor-chart__canvas" />
  </div>
</template>

<script setup lang="ts">
/**
 * 【P2-19】监控图表容器（ECharts 封装）
 *
 * <p>项目此前没有图表能力，本组件是全站第一个 ECharts 封装，统一收敛四件事：</p>
 * <ol>
 *     <li><b>按需引入</b>：只注册用到的柱状/折线/饼图与 Canvas 渲染器，避免整包引入；</li>
 *     <li><b>生命周期</b>：挂载初始化、选项变化 {@code setOption(notMerge)}、
 *         卸载 {@code dispose()}，<b>不留定时器与事件监听</b>；</li>
 *     <li><b>自适应</b>：监听容器尺寸变化（{@code ResizeObserver}）与窗口 resize，
 *         侧边栏折叠 / 时间范围切换导致布局变化时图表不会错位；</li>
 *     <li><b>空状态</b>：{@code empty} 为真时渲染统一空占位（复用基础组件 EmptyState），
 *         后端无数据时页面不白屏、不报错。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import {
  GridComponent,
  LegendComponent,
  TitleComponent,
  TooltipComponent
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { EChartsOption } from 'echarts'
import EmptyState from '@/components/base/EmptyState.vue'

echarts.use([
  BarChart,
  LineChart,
  PieChart,
  GridComponent,
  LegendComponent,
  TitleComponent,
  TooltipComponent,
  CanvasRenderer
])

const props = withDefaults(
  defineProps<{
    /** ECharts 配置项 */
    option: EChartsOption
    /** 容器高度（CSS 值） */
    height?: string
    /** 是否加载中 */
    loading?: boolean
    /** 是否展示空状态 */
    empty?: boolean
    /** 空状态文案 */
    emptyText?: string
  }>(),
  { height: '300px', loading: false, empty: false, emptyText: '暂无数据' }
)

const containerRef = ref<HTMLDivElement | null>(null)

/** ECharts 实例（卸载时必须 dispose，否则会残留 canvas 与内部定时器） */
let chart: echarts.ECharts | undefined

/** 容器尺寸监听器 */
let resizeObserver: ResizeObserver | undefined

/**
 * 初始化图表实例并写入配置
 */
function render(): void {
  if (props.empty || !containerRef.value) {
    return
  }
  if (!chart) {
    chart = echarts.init(containerRef.value)
  }
  // notMerge：时间范围切换后旧的 series 不应残留（例如从 6 根柱子变 3 根）
  chart.setOption(props.option, { notMerge: true })
}

/**
 * 窗口尺寸变化时重算布局
 */
function handleResize(): void {
  chart?.resize()
}

onMounted(() => {
  render()
  window.addEventListener('resize', handleResize)
  if (containerRef.value && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => handleResize())
    resizeObserver.observe(containerRef.value)
  }
})

watch(
  () => props.option,
  () => render(),
  { deep: true }
)

watch(
  () => props.empty,
  (value) => {
    if (value) {
      // 切到空状态：销毁实例，避免残留 canvas 覆盖空占位
      chart?.dispose()
      chart = undefined
    } else {
      // 从空状态恢复：模板重新渲染出容器后再初始化
      requestAnimationFrame(() => render())
    }
  }
)

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  resizeObserver?.disconnect()
  resizeObserver = undefined
  chart?.dispose()
  chart = undefined
})
</script>

<style scoped>
.monitor-chart {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
}

.monitor-chart__canvas {
  width: 100%;
  height: 100%;
}
</style>
