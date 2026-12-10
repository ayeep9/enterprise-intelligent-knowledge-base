import type { UserInfo } from '@/types/auth'
import type { ChatMessage, ChatSession } from '@/types/chat'
import type { DocumentItem } from '@/types/document'
import type { KbMember, KnowledgeBase } from '@/types/knowledgebase'

/**
 * Mock 数据与内存状态
 *
 * 用途：后端未启动（或某些接口尚未交付）时，让页面可以完整预览与自测 UI。
 * 数据形状**严格按后端 DTO 的类型定义**，因此关掉 mock 后前端代码无需改动。
 *
 * 注意：这是开发预览用的假数据，不是业务功能的替代品。
 */

/** 全量权限码（与后端 22 个权限点一致），mock 用户默认全部拥有 */
export const MOCK_PERMISSIONS = [
  'menu:system',
  'menu:kb',
  'menu:doc',
  'menu:chat',
  'system:user:list',
  'system:user:create',
  'system:user:update',
  'system:user:delete',
  'system:user:assign',
  'system:role:list',
  'system:role:assign',
  'kb:create',
  'kb:list',
  'kb:update',
  'kb:delete',
  'kb:member:manage',
  'kb:search',
  'doc:upload',
  'doc:list',
  'doc:delete',
  'doc:parse',
  'chat:ask'
]

/** Mock 登录用户 */
export const MOCK_USER: UserInfo = {
  id: 1,
  username: 'admin',
  nickname: '系统管理员',
  email: 'admin@example.com',
  status: 1,
  lastLoginTime: '2026-09-20T21:00:00',
  roles: ['ROLE_ADMIN'],
  permissions: MOCK_PERMISSIONS
}

/** Mock 内存状态（会话期间 CRUD 生效，刷新页面重置） */
export interface MockState {
  kbs: KnowledgeBase[]
  members: KbMember[]
  documents: DocumentItem[]
  sessions: ChatSession[]
  messages: Record<string, ChatMessage[]>
  /** 触发解析的时间戳，用于模拟"解析中 → 解析成功"的进度 */
  parseStartedAt: Record<number, number>
  seq: number
}

/**
 * 创建初始 mock 状态
 *
 * @returns 全新的内存状态
 */
export function createMockState(): MockState {
  const now = '2026-09-20T21:00:00'
  const kbs: KnowledgeBase[] = [
    {
      id: 1,
      name: '企业制度库',
      description: '员工手册、假期与报销制度',
      ownerId: 1,
      visibility: 1,
      docCount: 2,
      chunkCount: 6,
      status: 1,
      createTime: now,
      updateTime: now
    },
    {
      id: 2,
      name: '采购合同库',
      description: '供应商合同与验收材料（仅成员可见）',
      ownerId: 1,
      visibility: 0,
      docCount: 1,
      chunkCount: 3,
      status: 1,
      createTime: now,
      updateTime: now
    }
  ]

  const members: KbMember[] = [
    { id: 101, kbId: 2, subjectType: 'USER', subjectId: 2, perm: 'READ', createTime: now },
    { id: 102, kbId: 2, subjectType: 'ROLE', subjectId: 3, perm: 'WRITE', createTime: now }
  ]

  const documents: DocumentItem[] = [
    {
      id: 2001,
      kbId: 1,
      fileName: '员工手册.txt',
      fileExt: 'txt',
      contentType: 'text/plain',
      fileSize: 20480,
      fileMd5: 'mock-md5-2001',
      status: 2,
      statusDesc: '解析成功',
      chunkCount: 4,
      uploaderId: 1,
      createTime: now
    },
    {
      id: 2002,
      kbId: 1,
      fileName: '差旅报销标准.txt',
      fileExt: 'txt',
      contentType: 'text/plain',
      fileSize: 8192,
      fileMd5: 'mock-md5-2002',
      status: 3,
      statusDesc: '解析失败',
      chunkCount: 0,
      errorMsg: '未提取到文本内容（mock 演示的失败样例）',
      uploaderId: 1,
      createTime: now
    },
    {
      id: 2003,
      kbId: 2,
      fileName: '采购合同.txt',
      fileExt: 'txt',
      contentType: 'text/plain',
      fileSize: 15360,
      fileMd5: 'mock-md5-2003',
      status: 0,
      statusDesc: '待解析',
      chunkCount: 0,
      uploaderId: 1,
      createTime: now
    }
  ]

  const sessions: ChatSession[] = [
    {
      id: 'mock-session-1',
      userId: 1,
      title: '年假有几天',
      mode: 'local',
      lastQuestion: '那病假呢',
      messageCount: 4,
      createdAt: now,
      updatedAt: now
    }
  ]

  const messages: Record<string, ChatMessage[]> = {
    'mock-session-1': [
      {
        id: 'mock-m-1',
        sessionId: 'mock-session-1',
        role: 'USER',
        content: '年假有几天',
        citations: [],
        tools: [],
        steps: []
      },
      {
        id: 'mock-m-2',
        sessionId: 'mock-session-1',
        role: 'ASSISTANT',
        content:
          '【本地模拟模式】以下结论由规则规划器整合工具观测结果生成，未调用大模型。\n问题：年假有几天\n- 《员工手册.txt》（相关度 0.4577）：入职满一年可享受五天带薪年假。',
        mode: 'local',
        citations: [{ docName: '员工手册.txt', docId: 2001, kbId: 1, chunkId: 9001, score: 0.4577 }],
        tools: ['vector_search'],
        steps: [
          {
            round: 1,
            thought: '查询为单一检索诉求，直接调用向量检索工具。',
            toolName: 'vector_search',
            arguments: { query: '年假有几天' },
            success: true,
            observation: '检索到 1 条相关切片，最相关的是《员工手册.txt》（相关度 0.4577）'
          }
        ],
        rounds: 1,
        elapsedMs: 450,
        createdAt: now
      }
    ]
  }

  return { kbs, members, documents, sessions, messages, parseStartedAt: {}, seq: 1 }
}
