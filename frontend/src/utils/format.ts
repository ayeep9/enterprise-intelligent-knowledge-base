/**
 * 展示格式化工具
 *
 * 统一时间、文件大小、分值与长文本的展示口径，避免各页面各写一套。
 */

/**
 * 格式化时间
 *
 * 后端 LocalDateTime 序列化为 `2026-09-20T21:01:18`（部分场景带毫秒或时区），
 * 这里统一显示为 `2026-09-20 21:01:18`。
 *
 * @param value 时间字符串
 * @returns 展示文本，空值返回 '-'
 */
export function formatDateTime(value?: string): string {
  if (!value) {
    return '-'
  }
  return value
    .replace('T', ' ')
    .replace(/\.\d+/, '')
    .replace(/(Z|[+-]\d{2}:\d{2})$/, '')
    .slice(0, 19)
}

/**
 * 格式化文件大小
 *
 * @param bytes 字节数
 * @returns 如 `1.2 MB`
 */
export function formatFileSize(bytes?: number): string {
  if (bytes === undefined || bytes === null || bytes < 0) {
    return '-'
  }
  if (bytes < 1024) {
    return `${bytes} B`
  }
  const units = ['KB', 'MB', 'GB']
  let size = bytes / 1024
  let index = 0
  while (size >= 1024 && index < units.length - 1) {
    size /= 1024
    index += 1
  }
  return `${size.toFixed(size >= 100 ? 0 : 1)} ${units[index]}`
}

/**
 * 格式化耗时
 *
 * @param ms 毫秒
 * @returns 如 `450 ms` / `1.2 s`
 */
export function formatDuration(ms?: number): string {
  if (ms === undefined || ms === null || ms < 0) {
    return '-'
  }
  return ms < 1000 ? `${ms} ms` : `${(ms / 1000).toFixed(1)} s`
}

/**
 * 相关度分值格式化（后端保留 4 位小数）
 *
 * @param score 分值
 * @returns 展示文本
 */
export function formatScore(score?: number): string {
  return score === undefined || score === null ? '-' : score.toFixed(4)
}

/**
 * 长文本截断
 *
 * @param text  原文
 * @param limit 最大长度
 * @returns 截断后的文本
 */
export function ellipsis(text?: string, limit = 60): string {
  if (!text) {
    return '-'
  }
  return text.length > limit ? `${text.slice(0, limit)}…` : text
}
