import { apiPost } from './client'
import type { RoleCode, WorkstationMode } from '../types/api'

export interface DemoToken {
  token: string
  userId: string
  username: string
  roles: RoleCode[]
  wardIds: string[]
  departmentId: string | null
  expiresInSeconds: number
  workstation?: WorkstationMode | null
}

export function issueDemoToken(role: RoleCode, workstation?: WorkstationMode): Promise<DemoToken> {
  const body: { role: RoleCode; workstation?: WorkstationMode } = { role }
  if (workstation) {
    body.workstation = workstation
  }
  return apiPost<DemoToken>('/demo-auth/token', body)
}
