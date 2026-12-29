import { ROLE_CODES, type RoleCode, type WorkstationMode } from '../types/api'

export class JwtRejected extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'JwtRejected'
  }
}

export interface ParsedAccessToken {
  token: string
  userId: string
  username: string
  roles: RoleCode[]
  wardIds: string[]
  departmentId: string | null
  workstation: WorkstationMode | null
}

export function parseAccessToken(raw: string, nowSeconds = Date.now() / 1000): ParsedAccessToken {
  const token = stripBearer(raw)
  const parts = token.split('.')
  if (parts.length !== 3 || parts.some((part) => part.length === 0)) {
    throw new JwtRejected('令牌必须是三段 JWT')
  }
  let payload: unknown
  try {
    payload = JSON.parse(decodeBase64UrlUtf8(parts[1]))
  } catch {
    throw new JwtRejected('令牌无法解析，请粘贴完整 JWT')
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    throw new JwtRejected('令牌载荷无效')
  }
  const claims = payload as Record<string, unknown>
  if (typeof claims.exp === 'number' && claims.exp <= nowSeconds) {
    throw new JwtRejected('令牌已过期')
  }
  if (typeof claims.nbf === 'number' && claims.nbf > nowSeconds) {
    throw new JwtRejected('令牌尚未生效')
  }
  const roles = readRoles(claims.roles)
  if (roles.length === 0) {
    throw new JwtRejected('令牌里没有有效的住院角色')
  }
  return {
    token,
    userId: textClaim(claims.sub) || 'manual-user',
    username: textClaim(claims.username) || '联调用户',
    roles,
    wardIds: readWards(claims.wards),
    departmentId: textClaim(claims.departmentId),
    workstation: readWorkstation(claims.workstation),
  }
}

export function sessionTokenUsable(token: string, nowSeconds = Date.now() / 1000): boolean {
  const stripped = stripBearer(token)
  if (stripped.split('.').length !== 3) {
    return stripped.length > 0
  }
  try {
    parseAccessToken(stripped, nowSeconds)
    return true
  } catch {
    // 联合环境真实登录下发的是余组令牌：直登 JWT 与 SSO 工作台 token 均不含角色，
    // 角色随登录响应存入 sessionStorage。仅为刷新恢复会话放行未过期的余组令牌；
    // 手动粘贴登录仍走 parseAccessToken 严格校验，真实身份由后端复核。
    return isUnexpiredYuToken(stripped, nowSeconds)
  }
}

function isUnexpiredYuToken(token: string, nowSeconds: number): boolean {
  const parts = token.split('.')
  if (parts.length !== 3 || parts.some((part) => part.length === 0)) {
    return false
  }
  let payload: unknown
  try {
    payload = JSON.parse(decodeBase64UrlUtf8(parts[1]))
  } catch {
    return false
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return false
  }
  const claims = payload as Record<string, unknown>
  if (claims.roles !== undefined) {
    return false
  }
  if (claims.iss === 'carelink-yu-sso') {
    // SSO 工作台 token 绑定目标工作台；target 不在白名单时不恢复会话。
    if (claims.target !== 'outpatient' && claims.target !== 'inpatient') {
      return false
    }
  } else if (claims.iss !== 'carelink-yu') {
    return false
  }
  if (typeof claims.exp !== 'number' || claims.exp <= nowSeconds) {
    return false
  }
  if (typeof claims.nbf === 'number' && claims.nbf > nowSeconds) {
    return false
  }
  return true
}

export function decodeBase64UrlUtf8(segment: string): string {
  const base64 = segment.replace(/-/g, '+').replace(/_/g, '/')
  const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4)
  const binary = atob(padded)
  const bytes = new Uint8Array(binary.length)
  for (let index = 0; index < binary.length; index += 1) {
    bytes[index] = binary.charCodeAt(index)
  }
  return new TextDecoder('utf-8').decode(bytes)
}

function stripBearer(raw: string): string {
  return raw.trim().replace(/^Bearer\s+/i, '')
}

function readRoles(value: unknown): RoleCode[] {
  if (!Array.isArray(value)) {
    return []
  }
  return value.filter((role): role is RoleCode => ROLE_CODES.includes(role as RoleCode))
}

function readWards(value: unknown): string[] {
  if (!Array.isArray(value)) {
    return []
  }
  return value.filter((item): item is string => typeof item === 'string')
}

function textClaim(value: unknown): string | null {
  return typeof value === 'string' && value.length > 0 ? value : null
}

function readWorkstation(value: unknown): WorkstationMode | null {
  if (value === undefined || value === null) {
    return null
  }
  if (typeof value !== 'string') {
    throw new JwtRejected('令牌工作站类型无效')
  }
  const normalized = value.trim()
  if (normalized === 'INPATIENT' || normalized === 'OUTPATIENT') {
    return normalized
  }
  throw new JwtRejected('令牌工作站类型无效')
}
