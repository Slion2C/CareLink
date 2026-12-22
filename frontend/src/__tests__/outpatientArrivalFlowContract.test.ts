import { afterEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { InternalAxiosRequestConfig } from 'axios'
import { http, resetApiClientForTests } from '../api/client'
import { useOutpatientCall } from '../composables/useOutpatientCall'
import { callDisplayPhase } from '../components/outpatient/outpatientPanelHelpers'

/**
 * AGY 门诊叫号“确认患者到达 → 正式接诊 → 完成接诊”红灯契约测试（严禁编码实现方删改断言）：
 * 1. 叫号（callNext）后处于呼叫中（isCallArrived=false），重呼不误判为已到诊；
 * 2. 点击确认患者到达（confirmArrival）后切为已到诊并持久化（sessionStorage 可恢复），记录到诊时刻；
 * 3. 过号（skipPatient）、刷新队列不再为 currentCall（如重置演示数据）、或完成接诊（completeVisit）
 *    均清理到达态；完成接诊调用相对路径 /demo-auth/mock/outpatient-visits/{id}/complete 并释放 currentCall；
 * 4. 左侧队列卡片与主工作台具备“确认患者到达”“完成接诊”明确中文操作，0 storageUri / 0 baseURL:''。
 */
function okEnvelope(config: InternalAxiosRequestConfig, data: unknown) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-arrival-contract',
      timestamp: '2026-12-22T04:05:00Z',
    },
    status: 200,
    statusText: 'OK',
    headers: {},
    config,
  }
}

describe('Outpatient Call Arrival Confirmation & Visit Completion Contract', () => {
  const srcRoot = resolve(__dirname, '..')
  const originalBaseURL = http.defaults.baseURL

  afterEach(() => {
    http.defaults.baseURL = originalBaseURL
    resetApiClientForTests()
    http.defaults.adapter = undefined
    if (typeof window !== 'undefined' && window.sessionStorage) {
      window.sessionStorage.clear()
    }
  })

  it('tracks calling -> confirmed arrival -> skip/reset pruning -> completeVisit lifecycle', async () => {
    const visitDate = '2026-12-22'
    const requests: Array<{ method: string; url: string }> = []
    let currentCallPayload: Record<string, unknown> | null = null

    http.defaults.baseURL = 'https://clinic.carelink.test/api/inpatient/v1'
    http.defaults.adapter = async (config) => {
      const base = (config.baseURL ?? '').replace(/\/+$/, '')
      const path = config.url ?? ''
      const full = `${base}${path.startsWith('/') ? '' : '/'}${path}`
      const method = (config.method ?? 'get').toUpperCase()
      requests.push({ method, url: full })

      if (method === 'POST' && path.endsWith('/outpatient-visits/call-next')) {
        currentCallPayload = {
          registrationId: '60001',
          patientId: '10001',
          doctorId: '3001',
          departmentId: '1001',
          visitDate,
          queueNo: 1,
          status: 'IN_PROGRESS',
          calledAt: '2026-12-22T04:05:00Z',
          calledBy: '3001',
          callCount: 1,
          skipReason: null,
        }
        return okEnvelope(config, currentCallPayload)
      }
      if (method === 'POST' && path.endsWith('/outpatient-visits/60001/call')) {
        currentCallPayload = {
          ...(currentCallPayload ?? {}),
          registrationId: '60001',
          patientId: '10001',
          doctorId: '3001',
          departmentId: '1001',
          visitDate,
          queueNo: 1,
          status: 'IN_PROGRESS',
          callCount: 2,
        }
        return okEnvelope(config, currentCallPayload)
      }
      if (method === 'GET' && path.endsWith('/outpatient-visits/call-queue')) {
        return okEnvelope(config, {
          doctorId: '3001',
          visitDate,
          currentCall: currentCallPayload,
          waiting: [],
        })
      }
      if (method === 'POST' && path.endsWith('/demo-auth/mock/outpatient-visits/60001/complete')) {
        currentCallPayload = null
        return okEnvelope(config, {
          registrationId: '60001',
          patientId: '10001',
          doctorId: '3001',
          departmentId: '1001',
          visitDate,
          queueNo: 1,
          status: 'VISITED',
          calledAt: '2026-12-22T04:05:00Z',
          calledBy: '3001',
          callCount: 2,
          skipReason: null,
        })
      }
      if (method === 'POST' && path.endsWith('/outpatient-visits/60001/skip')) {
        currentCallPayload = null
        return okEnvelope(config, {
          registrationId: '60001',
          patientId: '10001',
          doctorId: '3001',
          departmentId: '1001',
          visitDate,
          queueNo: 1,
          status: 'SKIPPED',
          calledAt: '2026-12-22T04:05:00Z',
          calledBy: '3001',
          callCount: 2,
          skipReason: '未到',
        })
      }
      return okEnvelope(config, {})
    }

    const station = useOutpatientCall()
    await station.loadQueue(visitDate)

    // 1. 叫号后默认处于呼叫中（未确认到达）
    const firstCall = await station.callNext(visitDate)
    expect(firstCall?.registrationId).toBe('60001')
    expect(station.isCallArrived(firstCall)).toBe(false)
    expect(callDisplayPhase(firstCall, false).phase).toBe('CALLING')

    // 2. 重呼后仍未确认到达
    const recalled = await station.callPatient('60001')
    expect(recalled.callCount).toBe(2)
    expect(station.isCallArrived(recalled)).toBe(false)

    // 3. 点击确认患者到达 -> 变为已到诊，记录到诊时刻，且刷新实例可恢复
    station.confirmArrival(recalled)
    expect(station.isCallArrived(recalled)).toBe(true)
    expect(station.arrivalTimeOf(recalled)).toBeTruthy()
    expect(callDisplayPhase(recalled, true).phase).toBe('ARRIVED')

    const reloadedStation = useOutpatientCall()
    await reloadedStation.loadQueue(visitDate)
    expect(reloadedStation.isCallArrived(reloadedStation.queue.value?.currentCall)).toBe(true)

    // 4. 完成接诊 -> 调用相对路径 mock complete，清除到达态与 currentCall
    await reloadedStation.completeVisit('60001')
    expect(requests.some((r) =>
      r.method === 'POST'
      && r.url === 'https://clinic.carelink.test/api/inpatient/v1/demo-auth/mock/outpatient-visits/60001/complete',
    )).toBe(true)
    expect(reloadedStation.queue.value?.currentCall).toBeNull()
    expect(reloadedStation.isCallArrived(recalled)).toBe(false)

    // 5. 队列刷新后若该挂号不再是 currentCall，陈旧到达标记自动裁剪
    const secondCall = await reloadedStation.callNext(visitDate)
    reloadedStation.confirmArrival(secondCall)
    expect(reloadedStation.isCallArrived(secondCall)).toBe(true)
    currentCallPayload = null
    await reloadedStation.loadQueue(visitDate)
    expect(reloadedStation.isCallArrived(secondCall)).toBe(false)

    station.dispose()
    reloadedStation.dispose()
  })

  it('exposes arrival confirmation and visit completion controls in UI with zero storageUri', () => {
    const sidebar = readFileSync(resolve(srcRoot, 'components/outpatient/OutpatientQueueSidebar.vue'), 'utf8')
    const view = readFileSync(resolve(srcRoot, 'views/OutpatientStationView.vue'), 'utf8')

    expect(sidebar).toContain('确认患者到达')
    expect(sidebar).toContain('完成接诊')
    expect(sidebar).toContain('呼叫中')
    expect(sidebar).toContain('已到诊')

    expect(view).toContain('确认患者到达')
    expect(view).toContain('完成接诊')
    expect(view).toContain('呼叫中')
    expect(view).toContain('已到诊')

    for (const content of [sidebar, view]) {
      expect(content).not.toContain('storageUri')
      expect(content).not.toContain('storage_uri')
      expect(content).not.toContain("baseURL: ''")
    }
  })
})
