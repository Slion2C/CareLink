import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  parseCallbackParams,
  useAuthCallback,
  validUnifiedLoginUrl,
} from '../composables/useAuthCallback'
import * as authApi from '../api/auth'
import { routes } from '../router'

vi.mock('../api/auth', () => ({
  getAuthMode: vi.fn(),
  loginWithPassword: vi.fn(),
  exchangeAuthCallback: vi.fn(),
}))

const exchangeAuthCallback = vi.mocked(authApi.exchangeAuthCallback)

describe('统一登录跳转接收', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('query 一次性 code + target 解析为对应工作站', () => {
    expect(parseCallbackParams('?code=abc123&target=outpatient', '')).toEqual({
      code: 'abc123',
      token: undefined,
      target: 'outpatient',
      workstation: 'OUTPATIENT',
    })
    expect(parseCallbackParams('?code=abc123', '').target).toBe('inpatient')
  })

  it('fragment token + target 解析，token 不走 query', () => {
    const parsed = parseCallbackParams('', '#token=header.payload.sig&target=inpatient')
    expect(parsed.token).toBe('header.payload.sig')
    expect(parsed.workstation).toBe('INPATIENT')
  })

  it('query 带 token 直接拒绝（JWT 不进日志）', () => {
    expect(() => parseCallbackParams('?token=header.payload.sig&target=inpatient', ''))
      .toThrow('登录跳转方式不安全，请重新登录')
  })

  it('code 与 token 同时出现或都缺失时拒绝', () => {
    expect(() => parseCallbackParams('?code=abc', '#token=t')).toThrow('登录跳转已失效')
    expect(() => parseCallbackParams('', '')).toThrow('登录跳转已失效')
  })

  it('target 白名单外拒绝，防开放重定向', () => {
    expect(() => parseCallbackParams('?code=abc&target=https://evil.example', ''))
      .toThrow('登录跳转目标不在允许范围内')
  })

  it('receive 成功返回会话与工作站，失败映射中文提示', async () => {
    exchangeAuthCallback.mockResolvedValue({
      token: 'yu-token',
      userId: '42',
      username: '林知夏',
      roles: ['DOCTOR'],
      wardIds: [],
      departmentId: null,
      workstation: 'OUTPATIENT',
    })
    const { receive } = useAuthCallback()
    const result = await receive('?code=abc&target=outpatient', '')
    expect(exchangeAuthCallback).toHaveBeenCalledWith({
      code: 'abc',
      token: undefined,
      target: 'outpatient',
    })
    expect(result.session.username).toBe('林知夏')
    expect(result.workstation).toBe('OUTPATIENT')

    exchangeAuthCallback.mockRejectedValue(new Error('登录跳转已失效，请重新登录'))
    await expect(receive('?code=expired&target=inpatient', ''))
      .rejects.toThrow('登录跳转已失效，请重新登录')
  })

  it('统一登录地址仅接受 http/https 绝对地址', () => {
    expect(validUnifiedLoginUrl('http://yu.example/login')).toBe('http://yu.example/login')
    expect(validUnifiedLoginUrl('https://yu.example/login')).toBe('https://yu.example/login')
    expect(validUnifiedLoginUrl('javascript:alert(1)')).toBeNull()
    expect(validUnifiedLoginUrl('/login')).toBeNull()
    expect(validUnifiedLoginUrl('')).toBeNull()
    expect(validUnifiedLoginUrl(null)).toBeNull()
    expect(validUnifiedLoginUrl(undefined)).toBeNull()
  })

  it('/auth/callback 路由为公开接收页', () => {
    const route = routes.find((item) => item.path === '/auth/callback')
    expect(route?.meta?.public).toBe(true)
  })
})
