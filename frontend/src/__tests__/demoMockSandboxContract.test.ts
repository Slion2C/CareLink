import { afterEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { InternalAxiosRequestConfig } from 'axios'
import { http, resetApiClientForTests } from '../api/client'
import {
  completeMockExamRequest,
  completeMockOutpatientVisit,
  fetchMockScenarios,
  markMockPayOrderPaid,
  resetMockDemoData,
  simulateMockPatientArrival,
  triggerMockPharmacyEvent,
  resetDemoMockAdminTokenForTests,
} from '../api/demoMock'

/**
 * AGY 测试阶段虚拟联调沙箱前端红灯契约测试（严禁编码实现方删改断言）：
 * 1. demoMock.ts 全部 6 个虚拟接口使用相对路径（尊重自定义 VITE_API_BASE_URL），0 storageUri；
 *    mock 端点须 ADMIN 鉴权：先经演示登录取 ADMIN token（缓存复用），mock 请求带该 Authorization；
 * 2. AppShell.vue 仅在 DEV 模式（showDemoSwitch）下暴露“联调工具”入口与 DemoMockSandboxDrawer。
 */
function okEnvelope(config: InternalAxiosRequestConfig, data: unknown) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-mock-sandbox',
      timestamp: '2026-12-22T02:40:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  }
}

describe('Testing Stage Mock Sandbox Frontend Contract', () => {
  const srcRoot = resolve(__dirname, '..')
  const originalBaseURL = http.defaults.baseURL

  afterEach(() => {
    http.defaults.baseURL = originalBaseURL
    resetApiClientForTests()
    resetDemoMockAdminTokenForTests()
    http.defaults.adapter = undefined
  })

  it('calls all 6 demo-auth/mock endpoints via relative paths respecting custom baseURL', async () => {
    http.defaults.baseURL = 'https://custom.carelink.test/api/inpatient/v1'
    const requests: Array<{ method: string; url: string; authorization?: string }> = []
    http.defaults.adapter = async (config) => {
      const base = (config.baseURL ?? '').replace(/\/+$/, '')
      const path = config.url ?? ''
      const full = `${base}${path.startsWith('/') ? '' : '/'}${path}`
      const authorization = typeof config.headers?.get === 'function'
        ? config.headers.get('Authorization')
        : config.headers?.Authorization
      requests.push({
        method: (config.method ?? 'get').toUpperCase(),
        url: full,
        authorization: typeof authorization === 'string' ? authorization : undefined,
      })
      if (path.endsWith('/demo-auth/token')) {
        return okEnvelope(config, {
          token: 'admin-demo-token',
          userId: '90001',
          username: '陈国强',
          roles: ['ADMIN'],
          wardIds: [],
          departmentId: '1001',
          expiresInSeconds: 28800,
        })
      }
      return okEnvelope(config, { ok: true })
    }

    await fetchMockScenarios()
    await simulateMockPatientArrival({ doctorId: '3001', patientId: '10001', autoCheckIn: true })
    await completeMockOutpatientVisit('60001', { doctorId: '3001' })
    await markMockPayOrderPaid('PAY-1')
    await completeMockExamRequest('701', { examResult: '正常' })
    await triggerMockPharmacyEvent('CF202612220001', { pharmacyStatus: 'RETURNED', returnReason: '缺药' })
    await resetMockDemoData()

    expect(requests.map(({ method, url }) => ({ method, url }))).toEqual([
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/token' },
      { method: 'GET', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/scenarios' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/outpatient-visits/simulate-arrival' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/outpatient-visits/60001/complete' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/pay-orders/PAY-1/pay' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/exam-requests/701/complete' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/prescriptions/CF202612220001/pharmacy-event' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/reset' },
    ])
    // 全部 mock 请求以 ADMIN token 鉴权（医生角色直调会被后端 403 拦截）。
    for (const request of requests.filter((r) => r.url.includes('/demo-auth/mock/'))) {
      expect(request.authorization).toBe('Bearer admin-demo-token')
    }
  })

  it('mounts DemoMockSandboxDrawer behind DEV guard in AppShell without storageUri or baseURL bypass', () => {
    const shell = readFileSync(resolve(srcRoot, 'components/AppShell.vue'), 'utf8')
    expect(shell).toContain('DemoMockSandboxDrawer')
    expect(shell).toContain('联调工具')
    expect(shell).toContain('showDemoSwitch')

    for (const rel of ['api/demoMock.ts', 'components/DemoMockSandboxDrawer.vue']) {
      const text = readFileSync(resolve(srcRoot, rel), 'utf8')
      expect(text).not.toContain('storageUri')
      expect(text).not.toContain('storage_uri')
      expect(text).not.toContain("baseURL: ''")
    }
  })
})
