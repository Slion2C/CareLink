import { beforeEach, describe, expect, it, vi } from 'vitest'
import { getAuthMode, loginWithPassword } from '../api/auth'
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
})
