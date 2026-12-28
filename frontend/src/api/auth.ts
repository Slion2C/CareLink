import { apiGet, apiPost } from './client'
import type { RoleCode, WorkstationMode } from '../types/api'

/** 登录方式（后端 GET /auth/mode）：joint 真实登录与本地演示选岗位二选一由服务端开关决定。 */
export interface AuthMode {
  integrationMode: string
  demoAuthEnabled: boolean
  realLoginEnabled: boolean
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
