/**
 * 认证相关类型
 *
 * 对应后端 `auth/dto/LoginRequest`、`LoginResponse`、`UserInfoResponse`。
 */

import type { SnowflakeId } from './api'

/** 登录请求 */
export interface LoginParams {
  username: string
  password: string
}

/** 登录用户信息（同时用于登录响应与 /api/auth/me） */
export interface UserInfo {
  id: SnowflakeId
  username: string
  nickname: string
  email?: string
  phone?: string
  avatar?: string
  /** 账号状态：1=启用，0=停用 */
  status: number
  lastLoginTime?: string
  /** 角色编码集合，如 ROLE_ADMIN */
  roles: string[]
  /** 权限编码集合，前端据此控制菜单与按钮显隐 */
  permissions: string[]
}

/** 登录响应 */
export interface LoginResult {
  token: string
  tokenType: string
  /** 有效期（秒） */
  expiresIn: number
  user: UserInfo
}
