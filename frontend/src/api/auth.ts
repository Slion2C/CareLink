import { apiGet, apiPost } from './client'
import type { RoleCode, WorkstationMode } from '../types/api'

/** 登录方式（后端 GET /auth/mode）：joint 真实登录与本地演示选岗位二选一由服务端开关决定。 */
export interface AuthMode {
  integrationMode: string
  demoAuthEnabled: boolean
  realLoginEnabled: boolean
  /** 统一登录入口（余组登录页）完整地址，由后端配置下发；未配置为 null/缺省。 */
  unifiedLoginUrl?: string | null
}

/** 真实账号登录成功会话（后端 POST /auth/login）；roles 由服务端返回，令牌本身可能不含角色。 */
export interface RealLoginSession {
  token: string
  userId: string
  username: string
  roles: RoleCode[]
  wardIds: string[]
  departmentId: string | null
  workstation: WorkstationMode
}

export function getAuthMode(): Promise<AuthMode> {
  return apiGet<AuthMode>('/auth/mode')
}

export function loginWithPassword(
  username: string,
  password: string,
  workstation: WorkstationMode,
): Promise<RealLoginSession> {
  return apiPost<RealLoginSession>('/auth/login', { username, password, workstation })
}

/** 统一登录跳转目标白名单：门诊 / 住院工作台。 */
export type CallbackTarget = 'outpatient' | 'inpatient'

/**
 * 统一登录跳转接收（后端 POST /auth/callback）：一次性 code 与 fragment token
 * 二选一，服务端换码/验签 + 实时角色 + 岗位准入后返回同形会话。
 * token 只经请求体传递，不进 URL、不写日志。
 */
export function exchangeAuthCallback(payload: {
  code?: string
  token?: string
  target: CallbackTarget
}): Promise<RealLoginSession> {
  return apiPost<RealLoginSession>('/auth/callback', payload)
}

/** 退出：后端调余组内部 logout 注销工作台会话；失败由调用方仍清本地。 */
export function logoutSession(): Promise<null> {
  return apiPost<null>('/auth/logout', {})
}

export interface UserProfileDepartment {
  departmentId: string
  departmentName: string | null
  primary: boolean
  outpatientEnabled: boolean
}

export interface UserProfileWard {
  wardId: string
  wardCode: string | null
  wardName: string | null
  location: string | null
}

/** 当前登录人员聚合个人资料（后端 GET /auth/me，所有字段均来自真实主数据，缺失返回 null）。 */
export interface UserProfile {
  userId: string
  displayName: string | null
  roles: RoleCode[]
  workstation: WorkstationMode | null
  accountStatus: string | null
  staffType: string
  staffId: string | null
  employeeNo: string | null
  title: string | null
  nurseType: string | null
  departmentId: string | null
  departmentName: string | null
  departmentCode: string | null
  specialty: string | null
  specialtyTags: string[]
  outpatientEnabled: boolean | null
  departments: UserProfileDepartment[]
  wardScopeType: 'ALL' | 'SCOPED' | 'DEPARTMENT' | string
  wards: UserProfileWard[]
}

export function fetchCurrentUserProfile(): Promise<UserProfile> {
  return apiGet<UserProfile>('/auth/me')
}
