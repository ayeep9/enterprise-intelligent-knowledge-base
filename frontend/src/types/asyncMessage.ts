/**
 * 【P2-27】任务告警站内消息类型（与后端 `async/dto/AsyncMessageResponse` 对齐）。
 */

/** 告警消息 */
export interface AsyncMessageItem {
  /** 消息ID（字符串，避免大整数精度丢失） */
  msgId: string
  /** 关联异步任务ID（可空） */
  taskId?: string | null
  title: string
  content?: string | null
  /** 是否已读 */
  readFlag: boolean
  receiverId?: number | null
  createTime?: string | null
}

/** 消息列表查询条件 */
export interface AsyncMessageQuery {
  /** 未读过滤：undefined=全部，0=未读，1=已读 */
  readFlag?: number
  current: number
  size: number
}
