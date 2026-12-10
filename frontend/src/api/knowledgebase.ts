import { del, get, patch, post } from './request'
import type { SnowflakeId } from '@/types/api'
import type { KbFormData, KbMember, KbMemberFormData, KnowledgeBase } from '@/types/knowledgebase'

/**
 * 知识库与成员接口
 *
 * 后端：`knowledgebase/controller/KnowledgeBaseController`（阶段10 补齐）
 *   GET    /api/knowledge-bases                          我可见的知识库（kb:list）
 *   POST   /api/knowledge-bases                          创建（kb:create，当前用户即 owner）
 *   PATCH  /api/knowledge-bases/{id}                     修改（kb:update）
 *   DELETE /api/knowledge-bases/{id}                     删除（kb:delete，级联文档/切片/向量与成员）
 *   GET    /api/knowledge-bases/{id}/members             成员列表（kb:member:manage）
 *   POST   /api/knowledge-bases/{id}/members             新增成员（subjectType=USER/ROLE）
 *   PATCH  /api/knowledge-bases/{id}/members/{memberId}  调整权限级别
 *   DELETE /api/knowledge-bases/{id}/members/{memberId}  移除成员
 *
 * 背景：这组接口的契约在阶段9 做前端时**先行确定**（当时后端只有实体/Mapper/成员服务，
 * 没有 Controller，前端用 mock 过渡），阶段10 按同一契约实现，因此**前端无需任何改动**——
 * 只要 `VITE_MOCK_ENABLED` 为 false（默认），页面就直接走真实接口。
 *
 * 权限边界（与页面按钮显隐一一对应）：
 *   删除仅限所有者；成员管理限所有者或 ADMIN 成员；修改限所有者或 WRITE/ADMIN 成员。
 * 权限点全部复用阶段2 已初始化的既有权限，不需要重新执行 db 脚本。
 */

const BASE = '/knowledge-bases'

/**
 * 查询我可见的知识库列表
 *
 * @returns 知识库列表
 */
export function listKnowledgeBases(): Promise<KnowledgeBase[]> {
  return get<KnowledgeBase[]>(BASE)
}

/**
 * 创建知识库
 *
 * @param data 名称、描述、可见性
 * @returns 新建的知识库
 */
export function createKnowledgeBase(data: KbFormData): Promise<KnowledgeBase> {
  return post<KnowledgeBase>(BASE, data)
}

/**
 * 修改知识库
 *
 * @param id   知识库ID
 * @param data 名称、描述、可见性
 * @returns 更新后的知识库
 */
export function updateKnowledgeBase(id: SnowflakeId, data: KbFormData): Promise<KnowledgeBase> {
  return patch<KnowledgeBase>(`${BASE}/${id}`, data)
}

/**
 * 删除知识库
 *
 * @param id 知识库ID
 */
export function deleteKnowledgeBase(id: SnowflakeId): Promise<void> {
  return del<void>(`${BASE}/${id}`)
}

/**
 * 查询知识库成员
 *
 * @param kbId 知识库ID
 * @returns 成员列表
 */
export function listKbMembers(kbId: SnowflakeId): Promise<KbMember[]> {
  return get<KbMember[]>(`${BASE}/${kbId}/members`)
}

/**
 * 新增成员
 *
 * @param kbId 知识库ID
 * @param data 主体类型、主体ID、权限级别
 * @returns 新增的成员
 */
export function addKbMember(kbId: SnowflakeId, data: KbMemberFormData): Promise<KbMember> {
  return post<KbMember>(`${BASE}/${kbId}/members`, data)
}

/**
 * 调整成员权限级别
 *
 * @param kbId     知识库ID
 * @param memberId 成员记录ID
 * @param perm     新权限级别
 * @returns 更新后的成员
 */
export function updateKbMember(kbId: SnowflakeId, memberId: SnowflakeId, perm: string): Promise<KbMember> {
  return patch<KbMember>(`${BASE}/${kbId}/members/${memberId}`, { perm })
}

/**
 * 移除成员
 *
 * @param kbId     知识库ID
 * @param memberId 成员记录ID
 */
export function removeKbMember(kbId: SnowflakeId, memberId: SnowflakeId): Promise<void> {
  return del<void>(`${BASE}/${kbId}/members/${memberId}`)
}
