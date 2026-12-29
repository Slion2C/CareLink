import { beforeEach, describe, expect, it, vi } from 'vitest'
import { resolveLoginDisplay, useRealAuth } from '../composables/useRealAuth'
import * as authApi from '../api/auth'
import { ApiError } from '../api/client'

vi.mock('../api/auth', () => ({
  getAuthMode: vi.fn(),
  loginWithPassword: vi.fn(),
  exchangeAuthCallback: vi.fn(),
}))

const getAuthMode = vi.mocked(authApi.getAuthMode)
const loginWithPassword = vi.mocked(authApi.loginWithPassword)

describe('useRealAuth 登录方式切换', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('resolveLoginDisplay: 演示优先，其次真实登录，均关则不可用，未加载为确认中', () => {
    expect(resolveLoginDisplay(null)).toBe('loading')
    expect(resolveLoginDisplay({ integrationMode: 'local', demoAuthEnabled: true, realLoginEnabled: false })).toBe('demo')
    expect(resolveLoginDisplay({ integrationMode: 'local', demoAuthEnabled: true, realLoginEnabled: true })).toBe('demo')
    expect(resolveLoginDisplay({ integrationMode: 'joint', demoAuthEnabled: false, realLoginEnabled: true })).toBe('real')
    expect(resolveLoginDisplay({ integrationMode: 'joint', demoAuthEnabled: false, realLoginEnabled: false })).toBe('unavailable')
    // joint 已配置统一登录入口时降级为前往统一登录；地址非法回退账号密码表单；本地 demo 不受影响
    expect(resolveLoginDisplay({ integrationMode: 'joint', demoAuthEnabled: false, realLoginEnabled: true, unifiedLoginUrl: 'http://yu.example/login' })).toBe('unified')
    expect(resolveLoginDisplay({ integrationMode: 'joint', demoAuthEnabled: false, realLoginEnabled: true, unifiedLoginUrl: 'javascript:alert(1)' })).toBe('real')
    expect(resolveLoginDisplay({ integrationMode: 'local-stub', demoAuthEnabled: true, realLoginEnabled: false, unifiedLoginUrl: 'http://yu.example/login' })).toBe('demo')
  })

  it('loadMode 成功后按服务端开关切换展示形态', async () => {
    getAuthMode.mockResolvedValue({ integrationMode: 'joint', demoAuthEnabled: false, realLoginEnabled: true })
    const realAuth = useRealAuth()
    expect(realAuth.display.value).toBe('loading')

    await realAuth.loadMode()

    expect(realAuth.display.value).toBe('real')
    expect(realAuth.modeErrorMessage.value).toBe('')
    expect(realAuth.modeLoading.value).toBe(false)
  })

  it('loadMode 失败时回退演示选岗位显示并给出中文提示，不白屏', async () => {
    getAuthMode.mockRejectedValue(new Error('Network Error'))
    const realAuth = useRealAuth()

    await expect(realAuth.loadMode()).resolves.toBeNull()

    expect(realAuth.display.value).toBe('demo')
    expect(realAuth.modeErrorMessage.value).toContain('登录方式确认失败')
    expect(realAuth.modeLoading.value).toBe(false)
  })

  it('login 成功返回会话并透传工作站，账号去空白', async () => {
    loginWithPassword.mockResolvedValue({
      token: 'yu-token',
      userId: '1001',
      username: '张三',
      roles: ['DOCTOR'],
      wardIds: [],
      departmentId: '2001',
      workstation: 'OUTPATIENT',
    })
    const realAuth = useRealAuth()

    const session = await realAuth.login('  zhangsan ', 'secret', 'OUTPATIENT')

    expect(loginWithPassword).toHaveBeenCalledWith('zhangsan', 'secret', 'OUTPATIENT')
    expect(session.roles).toEqual(['DOCTOR'])
    expect(realAuth.errorMessage.value).toBe('')
    expect(realAuth.loginLoading.value).toBe(false)
  })

  it('login 空账号/空密码给出中文校验提示且不发请求', async () => {
    const realAuth = useRealAuth()

    await expect(realAuth.login('  ', 'secret', 'INPATIENT')).rejects.toThrow('请输入账号')
    expect(realAuth.errorMessage.value).toBe('请输入账号')
    await expect(realAuth.login('zhangsan', '', 'INPATIENT')).rejects.toThrow('请输入密码')
    expect(realAuth.errorMessage.value).toBe('请输入密码')
    expect(loginWithPassword).not.toHaveBeenCalled()
  })

  it('login 凭据错误映射为中文提示，不显示英文码', async () => {
    loginWithPassword.mockRejectedValue(new ApiError({
      code: 50002,
      message: '未登录或登录已失效',
      traceId: 'tr-1',
      timestamp: '2026-12-28T00:00:00Z',
    }))
    const realAuth = useRealAuth()

    await expect(realAuth.login('zhangsan', 'wrong', 'INPATIENT')).rejects.toBeInstanceOf(ApiError)
    expect(realAuth.errorMessage.value).toContain('账号或密码不正确')
    expect(realAuth.errorMessage.value).not.toMatch(/[A-Za-z]{3,}/)
    expect(realAuth.loginLoading.value).toBe(false)
  })
})
