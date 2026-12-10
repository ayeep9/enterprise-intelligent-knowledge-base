import { get, post } from './request'
import type { LoginParams, LoginResult, UserInfo } from '@/types/auth'

/**
 * 认证接口
 *
 * 后端：`auth/controller/AuthController`（阶段2交付）
 *   POST /api/auth/login   登录，返回 token 与用户信息（含权限码集合）
 *   GET  /api/auth/me      查询当前登录用户
 *   POST /api/auth/logout  退出登录
 */

/**
 * 登录
 *
 * @param data 用户名与密码
 * @returns 令牌与用户信息
 */
export function login(data: LoginParams): Promise<LoginResult> {
  return post<LoginResult>('/auth/login', data)
}

/**
 * 查询当前登录用户（用于刷新页面后恢复用户信息与权限）
 *
 * @returns 用户信息
 */
export function fetchCurrentUser(): Promise<UserInfo> {
  return get<UserInfo>('/auth/me')
}

/**
 * 退出登录
 */
export function logout(): Promise<void> {
  return post<void>('/auth/logout')
}
