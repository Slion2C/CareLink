import { apiPost } from './client'
import type { RoleCode } from '../types/api'

export interface DemoToken {
  token: string
  userId: string
  username: string
  roles: RoleCode[]
  wardIds: string[]
  departmentId: string | null
  expiresInSeconds: number
}

export function issueDemoToken(role: RoleCode): Promise<DemoToken> {
  return apiPost<DemoToken>('/demo-auth/token', { role })
}
