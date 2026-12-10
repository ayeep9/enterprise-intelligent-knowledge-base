/**
 * 【P4-03】cron 表达式展示工具。
 *
 * 背景：知识库定时清理卡片此前把后端返回的原始 cron（如 `0 0 3 * * ?`）直接渲染，
 * 空格在窄卡片里会被折行，看起来像"排版错乱"——调度本身一直是好的，坏的只是展示。
 *
 * 约定：
 * 1. **优先用后端下发的 `cronDescription`**（后端 `CronFormatUtil` 是唯一真值来源，口径一致）；
 * 2. 后端没给（老版本/字段缺失）时用本文件的兜底渲染，保证任何情况下都不把原始串直接铺开；
 * 3. 原始值永远保留，只是放到次要位置 + 等宽字体展示，便于运维核对。
 */

/** 无法解析时的提示前缀（与后端 `CronFormatUtil.INVALID_PREFIX` 保持一致） */
export const CRON_INVALID_PREFIX = '无法解析，按原始值展示：'

const WEEK_NAMES = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六']

/**
 * 把后端下发的描述文本按行拆开（后端用 `\n` 连接）。
 *
 * @param description 后端描述
 * @returns 行数组；空值返回空数组
 */
export function splitDescription(description?: string | null): string[] {
  if (!description) {
    return []
  }
  return description
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0)
}

/**
 * 本地兜底的逐行渲染（与后端同口径，但只做基础场景）。
 *
 * @param cron 原始表达式
 * @returns 行数组
 */
export function formatCronLines(cron?: string | null): string[] {
  if (!cron || !cron.trim()) {
    return ['未配置定时表达式']
  }
  const parts = cron.trim().split(/\s+/)
  if (parts.length < 5 || parts.length > 7) {
    return [`${CRON_INVALID_PREFIX}${cron.trim()}`]
  }
  const offset = parts.length === 5 ? -1 : 0
  const second = offset === 0 ? parts[0] : '0'
  const minute = parts[1 + offset]
  const hour = parts[2 + offset]
  const dayOfMonth = parts[3 + offset]
  const month = parts[4 + offset]
  const dayOfWeek = parts[5 + offset]

  const lines = [
    `秒：${describeNumber(second, '秒')}`,
    `分：${describeNumber(minute, '分')}`,
    `时：${describeNumber(hour, '时')}`,
    `日：${describeDayOfMonth(dayOfMonth)}`,
    `月：${describeMonth(month)}`,
    `周：${describeDayOfWeek(dayOfWeek)}`
  ]
  const summary = describeSchedule(second, minute, hour, dayOfMonth, month, dayOfWeek)
  if (summary) {
    lines.push(`概览：${summary}`)
  }
  return lines
}

/**
 * 展示用行：优先后端描述，其次本地兜底。
 *
 * @param cron 原始表达式
 * @param description 后端描述
 * @returns 行数组
 */
export function cronLines(cron?: string | null, description?: string | null): string[] {
  const backend = splitDescription(description)
  return backend.length > 0 ? backend : formatCronLines(cron)
}

/**
 * 判断描述是否只包含"未配置/无法解析"这类异常提示（用于决定是否显示警告色）。
 *
 * @param lines 描述行
 * @returns true 表示异常
 */
export function isCronWarning(lines: string[]): boolean {
  if (lines.length !== 1) {
    return false
  }
  return lines[0].startsWith(CRON_INVALID_PREFIX) || lines[0] === '未配置定时表达式'
}

function describeNumber(field: string, unit: string): string {
  if (field === '*') {
    return `每个${unit}`
  }
  if (field.startsWith('*/')) {
    return `每 ${field.slice(2)} ${unit}`
  }
  if (field.includes('/')) {
    const [from, step] = field.split('/', 2)
    return `从 ${from} 起，每 ${step} ${unit}`
  }
  if (field.includes('-')) {
    return `${field.replace('-', ' 至 ')} ${unit}`
  }
  if (field.includes(',')) {
    return `第 ${field.replace(/,/g, '、')} ${unit}`
  }
  return /^\d+$/.test(field) ? `第 ${field} ${unit}` : field
}

function isAnyOrUnspecified(field: string): boolean {
  return field === '*' || field === '?'
}

function describeDayOfMonth(field: string): string {
  if (isAnyOrUnspecified(field)) {
    return '每天'
  }
  if (field.startsWith('*/')) {
    return `每 ${field.slice(2)} 天`
  }
  if (field.toUpperCase() === 'L') {
    return '每月最后一天'
  }
  return `每月 ${field.replace(/,/g, '、')} 号`
}

function describeMonth(field: string): string {
  if (field === '*') {
    return '每月'
  }
  return `${field.replace(/,/g, '、')} 月`
}

function describeDayOfWeek(field: string): string {
  if (isAnyOrUnspecified(field)) {
    return '不限（每天）'
  }
  const names = field.split(',').map((part) => weekName(part))
  return names.join('、')
}

function weekName(raw: string): string {
  const value = raw.trim()
  // Quartz：1=SUN … 7=SAT，0 也按周六处理（与后端一致）
  const numeric = Number(value)
  if (Number.isInteger(numeric) && numeric >= 0 && numeric <= 7) {
    const index = numeric === 7 || numeric === 0 ? 6 : numeric - 1
    return WEEK_NAMES[index]
  }
  const english = ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN']
  const upper = value.toUpperCase()
  const hit = english.findIndex((code) => upper.startsWith(code))
  return hit >= 0 ? WEEK_NAMES[(hit + 1) % 7] : `星期${value}`
}

function describeSchedule(
  second: string,
  minute: string,
  hour: string,
  dayOfMonth: string,
  month: string,
  dayOfWeek: string
): string | null {
  if (month !== '*' || !isAnyOrUnspecified(dayOfMonth)) {
    return null
  }
  const everyDay = isAnyOrUnspecified(dayOfWeek)
  const isNum = (v: string): boolean => /^\d+$/.test(v)
  if (second === '*' && minute === '*' && hour === '*' && everyDay) {
    return '每分钟执行'
  }
  if (isNum(second) && minute === '*' && hour === '*' && everyDay) {
    return `每分钟第 ${second} 秒执行`
  }
  if (isNum(second) && isNum(minute) && hour === '*' && everyDay) {
    return `每小时第 ${minute} 分 ${second} 秒执行`
  }
  if (isNum(second) && isNum(minute) && isNum(hour)) {
    const time = `${pad(hour)}:${pad(minute)}:${pad(second)}`
    if (everyDay) {
      return `每天 ${time} 执行`
    }
    const week = describeDayOfWeek(dayOfWeek)
    if (week.startsWith('星期')) {
      return `${week} ${time} 执行`
    }
  }
  return null
}

function pad(value: string): string {
  return value.padStart(2, '0')
}
