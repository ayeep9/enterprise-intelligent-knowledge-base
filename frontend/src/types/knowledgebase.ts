/**
 * 知识库与成员类型
 *
 * 字段与后端实体 `KnowledgeBase`、`KbMember` 对齐。
 *
 * ⚠️ 重要说明（阶段9）：后端 `knowledgebase` 模块目前**只有实体/Mapper/成员权限服务，
 * 没有对外 REST 接口**。因此本模块的类型定义是"按既有表结构与服务语义确定的接口契约"，
 * 当前由 mock 提供数据（见 `src/mock`），后端补齐接口后把 `VITE_MOCK_ENABLED` 关掉即可切真数据，
 * 前端代码无需改动。完整的接口契约清单见 frontend/README.md。
 */

import type { SnowflakeId } from './api'

/** 知识库 */
export interface KnowledgeBase {
  id: SnowflakeId
  name: string
  description?: string
  cover?: string
  ownerId: SnowflakeId
  /** 可见性：0=私有（仅成员可见），1=公开（全员可读） */
  visibility: number
  /** 文档数量（冗余计数） */
  docCount: number
  /** 切片数量（冗余计数） */
  chunkCount: number
  /** 状态：1=正常，0=停用 */
  status: number
  /** 【P2-23】单文档最大快照数；null/undefined = 继承全局配置 */
  snapshotMaxCount?: number | null
  /** 【P2-23】快照保留天数；null/undefined = 继承全局配置 */
  snapshotRetainDays?: number | null
  /** 【P2-23】是否开启文档快照：1=开启，0=关闭 */
  snapshotEnabled?: number | null
  createTime?: string
  updateTime?: string
}

/** 知识库创建/编辑表单 */
export interface KbFormData {
  name: string
  description?: string
  visibility: number
  /** 【P2-23】是否开启文档快照（1 开启 / 0 关闭） */
  snapshotEnabled?: number
  /** 【P2-23】单文档最大快照数；null = 继承全局 */
  snapshotMaxCount?: number | null
  /** 【P2-23】快照保留天数；null = 继承全局 */
  snapshotRetainDays?: number | null
}

/** 知识库成员（主体可以是用户或角色） */
export interface KbMember {
  id: SnowflakeId
  kbId: SnowflakeId
  subjectType: KbSubjectType
  /** 用户ID 或 角色ID */
  subjectId: SnowflakeId
  perm: KbPerm
  createTime?: string
}

/** 成员主体类型，与后端 KbMember.SUBJECT_USER / SUBJECT_ROLE 一致 */
export type KbSubjectType = 'USER' | 'ROLE'

/** 成员权限级别，与后端 KbMember.PERM_* 一致 */
export type KbPerm = 'READ' | 'WRITE' | 'ADMIN'

/** 成员新增/编辑表单 */
export interface KbMemberFormData {
  subjectType: KbSubjectType
  subjectId: number | null
  perm: KbPerm
}

/** 可见性枚举 */
export const KB_VISIBILITY = {
  PRIVATE: 0,
  PUBLIC: 1
} as const

/** 权限级别选项（用于下拉与标签展示） */
export const KB_PERM_OPTIONS: Array<{ value: KbPerm; label: string; type: 'info' | 'warning' | 'success' }> = [
  { value: 'READ', label: '只读', type: 'info' },
  { value: 'WRITE', label: '可写', type: 'warning' },
  { value: 'ADMIN', label: '管理', type: 'success' }
]

/** 权限级别中文名 */
export function kbPermLabel(perm: KbPerm): string {
  return KB_PERM_OPTIONS.find((item) => item.value === perm)?.label ?? perm
}
