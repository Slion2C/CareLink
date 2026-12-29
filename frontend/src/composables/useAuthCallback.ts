import { exchangeAuthCallback, type CallbackTarget, type RealLoginSession } from '../api/auth'
import type { WorkstationMode } from '../types/api'
import { toUserErrorMessage } from '../utils/userErrorMessage'

export type { CallbackTarget } from '../api/auth'

export interface ParsedCallback {
  code?: string
  token?: string
  target: CallbackTarget
  workstation: WorkstationMode
}

/**
 * 解析统一登录跳转参数（纯函数，便于单测）：
 * - 一次性 code 走 query（?code=xxx&target=outpatient|inpatient）；
 * - 联调期 token 只允许走 fragment（#token=<JWT>&target=...），query 带 token 直接拒绝，
 *   避免 JWT 进服务器日志/Referer；
 * - code 与 token 二选一；target 白名单 outpatient/inpatient，缺省住院，其余拒绝；
 * - 解析失败抛中文 Error，调用方提示后跳回对应登录页。
 */
export function parseCallbackParams(search: string, hash: string): ParsedCallback {
  const query = new URLSearchParams(search.startsWith('?') ? search.slice(1) : search)
  const fragment = new URLSearchParams(hash.startsWith('#') ? hash.slice(1) : hash)

  if (query.has('token')) {
    throw new Error('登录跳转方式不安全，请重新登录')
  }
  const code = query.get('code')?.trim() || undefined
  const token = fragment.get('token')?.trim() || undefined
  if (Boolean(code) === Boolean(token)) {
    throw new Error('登录跳转已失效，请重新登录')
  }
  const rawTarget = (query.get('target') ?? fragment.get('target') ?? 'inpatient')
    .trim()
    .toLowerCase()
  if (rawTarget !== 'outpatient' && rawTarget !== 'inpatient') {
    throw new Error('登录跳转目标不在允许范围内，请重新登录')
  }
  const target = rawTarget as CallbackTarget
  return {
    code,
    token,
    target,
    workstation: target === 'outpatient' ? 'OUTPATIENT' : 'INPATIENT',
  }
}

/**
 * 校验后端下发的统一登录地址：仅接受 http/https 绝对地址，
 * 防配置误填 javascript: 等危险协议或相对路径造成开放重定向。
 */
export function validUnifiedLoginUrl(raw: string | null | undefined): string | null {
  if (!raw || !raw.trim()) {
    return null
  }
  try {
    const url = new URL(raw.trim())
    return url.protocol === 'http:' || url.protocol === 'https:' ? url.toString() : null
  } catch {
    return null
  }
}

/** 统一登录跳转接收：解析 → 立即清 URL（fragment 不留浏览器历史）→ 服务端换码/验签。 */
export function useAuthCallback() {
  async function receive(search: string, hash: string): Promise<{
    session: RealLoginSession
    workstation: WorkstationMode
  }> {
    const parsed = parseCallbackParams(search, hash)
    try {
      const session = await exchangeAuthCallback({
        code: parsed.code,
        token: parsed.token,
        target: parsed.target,
      })
      return { session, workstation: session.workstation }
    } catch (error) {
      throw new Error(callbackErrorMessage(error))
    }
  }

  return { receive }
}

function callbackErrorMessage(error: unknown): string {
  const message = toUserErrorMessage(error, '登录跳转已失效，请重新登录')
  // 未登录类泛化提示在跳转场景的真实含义是凭证失效/无权进入，避免误导为会话过期。
  if (message === '登录状态已失效，请重新登录' || message === '未登录或登录已失效') {
    return '登录跳转已失效，请重新登录'
  }
  return message
}
