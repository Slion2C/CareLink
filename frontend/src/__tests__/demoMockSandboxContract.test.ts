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
} from '../api/demoMock'

/**
 * AGY 测试阶段虚拟联调沙箱前端红灯契约测试（严禁编码实现方删改断言）：
 * 1. demoMock.ts 全部 6 个虚拟接口使用相对路径（尊重自定义 VITE_API_BASE_URL），0 storageUri；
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
    http.defaults.adapter = undefined
  })

  it('calls all 6 demo-auth/mock endpoints via relative paths respecting custom baseURL', async () => {
    http.defaults.baseURL = 'https://custom.carelink.test/api/inpatient/v1'
    const requests: Array<{ method: string; url: string }> = []
    http.defaults.adapter = async (config) => {
      const base = (config.baseURL ?? '').replace(/\/+$/, '')
      const path = config.url ?? ''
      const full = `${base}${path.startsWith('/') ? '' : '/'}${path}`
      requests.push({ method: (config.method ?? 'get').toUpperCase(), url: full })
      return okEnvelope(config, { ok: true })
    }

    await fetchMockScenarios()
    await simulateMockPatientArrival({ doctorId: '3001', patientId: '10001', autoCheckIn: true })
    await completeMockOutpatientVisit('60001', { doctorId: '3001' })
    await markMockPayOrderPaid('PAY-1')
    await completeMockExamRequest('701', { examResult: '正常' })
    await triggerMockPharmacyEvent('CF202612220001', { pharmacyStatus: 'RETURNED', returnReason: '缺药' })
    await resetMockDemoData()

    expect(requests).toEqual([
      { method: 'GET', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/scenarios' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/outpatient-visits/simulate-arrival' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/outpatient-visits/60001/complete' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/pay-orders/PAY-1/pay' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/exam-requests/701/complete' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/prescriptions/CF202612220001/pharmacy-event' },
      { method: 'POST', url: 'https://custom.carelink.test/api/inpatient/v1/demo-auth/mock/reset' },
    ])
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
