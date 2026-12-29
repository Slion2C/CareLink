import { beforeEach, describe, expect, it, vi } from 'vitest'
import { exchangeAuthCallback, getAuthMode, loginWithPassword } from '../api/auth'
import * as client from '../api/client'

vi.mock('../api/client', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
}))

describe('api/auth 契约路径', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('getAuthMode 走 GET /auth/mode（baseURL 已含 /api/inpatient/v1）', async () => {
    vi.mocked(client.apiGet).mockResolvedValue({
      integrationMode: 'joint',
      demoAuthEnabled: false,
      realLoginEnabled: true,
    })

    const mode = await getAuthMode()

    expect(client.apiGet).toHaveBeenCalledWith('/auth/mode')
    expect(mode.realLoginEnabled).toBe(true)
  })

  it('loginWithPassword 走 POST /auth/login 并携带账号、密码与工作站', async () => {
    vi.mocked(client.apiPost).mockResolvedValue({
      token: 'yu-token',
      userId: '1001',
      username: '张三',
      roles: ['RESIDENT'],
      wardIds: ['W01'],
      departmentId: null,
      workstation: 'INPATIENT',
    })

    const session = await loginWithPassword('zhangsan', 'secret', 'INPATIENT')

    expect(client.apiPost).toHaveBeenCalledWith('/auth/login', {
      username: 'zhangsan',
      password: 'secret',
      workstation: 'INPATIENT',
    })
    expect(session.roles).toEqual(['RESIDENT'])
  })
  it('exchangeAuthCallback 走 POST /auth/callback 并携带 code 与 target', async () => {
    vi.mocked(client.apiPost).mockResolvedValue({
      token: 'yu-token',
      userId: '42',
      username: '林知夏',
      roles: ['DOCTOR'],
      wardIds: [],
      departmentId: null,
      workstation: 'OUTPATIENT',
    })

    const session = await exchangeAuthCallback({ code: 'one-time-code', target: 'outpatient' })

    expect(client.apiPost).toHaveBeenCalledWith('/auth/callback', {
      code: 'one-time-code',
      target: 'outpatient',
    })
    expect(session.username).toBe('林知夏')
  })
})
