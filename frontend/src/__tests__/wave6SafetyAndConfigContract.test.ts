import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { AxiosError, type AxiosHeaders, type InternalAxiosRequestConfig } from 'axios'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { routes, applyAuthGuards } from '../router'
import { useAuthStore } from '../stores/auth'
import { rolePermissions } from '../composables/useRolePermissions'
import { http, resetApiClientForTests, setTokenProvider } from '../api/client'
import { InpatientErrorCode, type RoleCode } from '../types/api'
import { useClinicalSafety } from '../composables/useClinicalSafety'
import { useAdvancedConfig } from '../composables/useAdvancedConfig'
import type { CriticalValueAlert, HandoverReport } from '../api/clinicalSafety'
import type { NurseZone, RagKnowledgeDoc, RagSkill, WardFloorLayout } from '../api/advancedConfig'

/**
 * AGY T6B 批次 2（Issue #15）前端危急值/SBAR 交接班（L-01~L-03）与高级配置（I-16~I-26）
 * 路由门禁、7 角色权限、API 契约、幂等键、冲突刷新及禁露 storageUri 红灯契约测试（严禁实现方删改断言）。
 */

function fullUrlOf(config: InternalAxiosRequestConfig): string {
  const base = (config.baseURL ?? '').replace(/\/+$/, '')
  const path = config.url ?? ''
  if (/^https?:\/\//i.test(path) || path.startsWith(base + '/')) {
    return path
  }
  return `${base}${path.startsWith('/') ? '' : '/'}${path}`
}

function okEnvelope(config: InternalAxiosRequestConfig, data: unknown, status = 200) {
  return {
    data: {
      code: 200,
      message: '成功',
      data,
      traceId: 'tr-t6b-ok',
      timestamp: '2026-12-21T05:00:00Z',
    },
    status,
    statusText: 'OK',
    headers: {},
    config,
  }
}

function errEnvelope(config: InternalAxiosRequestConfig, httpStatus: number, code: number, message: string) {
  return new AxiosError(message, 'ERR_BAD_REQUEST', config, undefined, {
    data: {
      code,
      message,
      data: null,
      traceId: 'tr-t6b-err-' + code,
      timestamp: '2026-12-21T05:00:00Z',
    },
    status: httpStatus,
    statusText: 'Error',
    headers: {} as AxiosHeaders,
    config,
  })
}

function sampleAlert(overrides: Partial<CriticalValueAlert> = {}): CriticalValueAlert {
  return {
    alertId: '7001',
    alertNo: 'CV202612210001',
    encounterId: '5001',
    inpatientNo: 'IP202612210001',
    bedCode: '301-01',
    sourceType: 'LIS',
    itemName: '血清钾',
    valueText: '6.8 mmol/L',
    refRange: '3.5-5.5 mmol/L',
    reportedAt: '2026-12-21T01:00:00Z',
    deadlineAt: '2026-12-21T01:30:00Z',
    status: 'UNACKED',
    escalated: true,
    actionNote: null,
    handledBy: null,
    handledAt: null,
    linkedEmrRecordId: null,
    createdAt: '2026-12-21T01:00:00Z',
    version: 0,
    ...overrides,
  }
}

function sampleHandover(overrides: Partial<HandoverReport> = {}): HandoverReport {
  return {
    wardId: 'W01',
    shiftCode: 'DAY',
    generatedAt: '2026-12-21T05:00:00Z',
    patientCount: 1,
    criticalCount: 1,
    items: [
      {
        encounterId: '5001',
        inpatientNo: 'IP202612210001',
        patientName: '张心内',
        bedCode: '301-01',
        situation: '301-01床，不稳定型心绞痛',
        background: '过敏史未知；在院第 2 天',
        assessment: '存在未闭环危急值（血清钾 6.8 mmol/L）',
        recommendation: '请优先复查电解质并完成危急值签收',
        highRiskFlags: ['ALLERGY_UNKNOWN', 'CRITICAL_VALUE'],
        pendingTasks: ['心电监护'],
        alerts: ['血清钾 6.8 mmol/L'],
      },
    ],
    ...overrides,
  }
}

describe('Wave 6 Clinical Safety & Advanced Config Frontend Contract (T6B-2)', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    resetApiClientForTests()
    http.defaults.adapter = undefined
  })

  it('enforces /handover route and canAckCriticalValue across all 7 roles', async () => {
    const router = createRouter({ history: createMemoryHistory(), routes })
    applyAuthGuards(router)

    await router.push('/handover')
    await router.isReady()
    expect(router.currentRoute.value.path).toBe('/login')

    const auth = useAuthStore()
    auth.setSession({ userId: '9001', username: 'admin', roles: ['ADMIN'], token: 'tok-admin', wardIds: [] })
    await router.push('/handover')
    expect(router.currentRoute.value.path).toBe('/config')

    auth.setSession({
      userId: '9002',
      username: 'mixed',
      roles: ['ADMIN', 'RESIDENT'],
      token: 'tok-mix',
      wardIds: ['W01'],
    })
    await router.push('/handover')
    expect(router.currentRoute.value.path).toBe('/config')

    const clinicalRoles: RoleCode[] = ['RESIDENT', 'ATTENDING', 'CHIEF', 'NURSE', 'HEAD_NURSE', 'QC_OFFICER']
    for (const role of clinicalRoles) {
      auth.setSession({ userId: '2001', username: role, roles: [role], token: 'tok-' + role, wardIds: ['W01'] })
      await router.push('/handover')
      expect(router.currentRoute.value.path).toBe('/handover')
    }

    expect(rolePermissions(['RESIDENT']).canAckCriticalValue).toBe(true)
    expect(rolePermissions(['ATTENDING']).canAckCriticalValue).toBe(true)
    expect(rolePermissions(['CHIEF']).canAckCriticalValue).toBe(true)
    expect(rolePermissions(['NURSE']).canAckCriticalValue).toBe(false)
    expect(rolePermissions(['HEAD_NURSE']).canAckCriticalValue).toBe(false)
    expect(rolePermissions(['QC_OFFICER']).canAckCriticalValue).toBe(false)
    expect(rolePermissions(['ADMIN']).canAckCriticalValue).toBe(false)
    expect(rolePermissions(['ADMIN', 'RESIDENT']).canAckCriticalValue).toBe(false)
  })

  it('covers L-01/L-02/L-03 contracts, idempotency key reuse, and conflict refresh in useClinicalSafety', async () => {
    setTokenProvider(() => 'tok-doc')
    const calls: Array<{ method: string; url: string; key?: string; body?: unknown }> = []
    let ackAttempt = 0

    http.defaults.adapter = async (config) => {
      const method = (config.method ?? 'get').toUpperCase()
      const url = fullUrlOf(config)
      const headers = config.headers as Record<string, unknown> | undefined
      const key = typeof headers?.['Idempotency-Key'] === 'string' ? headers['Idempotency-Key'] : undefined
      const body = typeof config.data === 'string' ? JSON.parse(config.data) : config.data
      calls.push({ method, url, key, body })

      if (method === 'GET' && url === '/api/inpatient/v1/wards/W01/critical-values') {
        return okEnvelope(config, [sampleAlert({ version: ackAttempt > 0 ? 1 : 0 })])
      }
      if (method === 'POST' && url === '/api/inpatient/v1/critical-values/7001/ack') {
        ackAttempt += 1
        if (ackAttempt === 1) {
          throw errEnvelope(config, 409, InpatientErrorCode.VERSION_CONFLICT, '危急值已被其他人更新，请刷新')
        }
        return okEnvelope(config, sampleAlert({
          status: 'ACKED',
          actionNote: '已静推葡萄糖酸钙并复查电解质',
          linkedEmrRecordId: '8801',
          version: 2,
        }))
      }
      if (method === 'GET' && url === '/api/inpatient/v1/wards/W01/handover-report') {
        return okEnvelope(config, sampleHandover())
      }
      throw errEnvelope(config, 404, InpatientErrorCode.NOT_FOUND, 'Unexpected ' + method + ' ' + url)
    }

    const safety = useClinicalSafety()
    await safety.loadAlerts('W01', { status: 'UNACKED' })
    expect(safety.alerts.value).toHaveLength(1)

    // 首次签收遇到 50007 版本冲突：自动刷新最新队列并保留错误提示
    await expect(
      safety.ackAlert('W01', '7001', { actionNote: '已静推葡萄糖酸钙并复查电解质', version: 0 }),
    ).rejects.toThrow()
    expect(safety.errorMessage.value).toContain('刷新')
    expect(safety.alerts.value[0]?.version).toBe(1)

    // 用最新版本号重试签收成功，携带 Idempotency-Key 且回填 linkedEmrRecordId
    const acked = await safety.ackAlert('W01', '7001', { actionNote: '已静推葡萄糖酸钙并复查电解质', version: 1 })
    expect(acked.status).toBe('ACKED')
    expect(acked.linkedEmrRecordId).toBe('8801')
    const ackCalls = calls.filter((c) => c.method === 'POST' && c.url.endsWith('/7001/ack'))
    expect(ackCalls).toHaveLength(2)
    expect(ackCalls[0]?.key).toBeTruthy()
    expect(ackCalls[1]?.key).toBeTruthy()

    await safety.loadHandover('W01', { shiftCode: 'DAY', date: '2026-12-21' })
    expect(safety.handover.value?.patientCount).toBe(1)
    expect(safety.handover.value?.items[0]?.highRiskFlags).toContain('ALLERGY_UNKNOWN')
  })

  it('covers I-16~I-26 API contracts with Idempotency-Key and forbids storageUri in advanced config sources', async () => {
    setTokenProvider(() => 'tok-admin')
    const calls: Array<{ method: string; url: string; key?: string }> = []

    const sampleFloor: WardFloorLayout = {
      layoutId: '101',
      wardId: 'W01',
      floorCode: '3F',
      layoutVersion: 1,
      layout: { scale: 1, rooms: [] },
      active: true,
      updatedBy: '9001',
      createdAt: '2026-12-21T05:00:00Z',
      updatedAt: '2026-12-21T05:00:00Z',
    }
    const sampleZone: NurseZone = {
      zoneId: '201',
      wardId: 'W01',
      zoneCode: 'A',
      zoneName: 'A区',
      primaryNurseId: '4011',
      primaryNurseName: '护士',
      allowSoloHighRisk: true,
      status: 'ACTIVE',
      rooms: [{ roomId: '301', roomNo: '301' }],
      createdAt: '2026-12-21T05:00:00Z',
      updatedAt: '2026-12-21T05:00:00Z',
    }
    const sampleDoc: RagKnowledgeDoc = {
      docId: '301',
      docCode: 'GUIDE-01',
      docTitle: '冠脉指南',
      sourceType: 'GUIDELINE',
      version: '2026.1',
      abstractText: '双联抗血小板规范',
      departmentScope: '心内科',
      icdCodes: ['I20.0'],
      riskTags: ['抗栓'],
      authorityScore: 0.95,
      ownerDept: '药学部',
      fileId: '700001',
      chromaCollection: 'cardiology',
      chunkCount: 0,
      status: 'ACTIVE',
      uploadedBy: '9001',
      maintainedBy: '9001',
      createdAt: '2026-12-21T05:00:00Z',
      updatedAt: '2026-12-21T05:00:00Z',
    }
    const sampleSkill: RagSkill = {
      skillId: '401',
      skillCode: 'SKILL-01',
      skillName: '冠脉抗栓技能',
      abstractText: '命中冠脉关键词触发',
      triggerKeywords: ['冠脉'],
      ragScope: { sourceTypes: ['GUIDELINE'] },
      topK: 5,
      minScore: 0.6,
      status: 'ACTIVE',
      maintainedBy: '9001',
      createdAt: '2026-12-21T05:00:00Z',
      updatedAt: '2026-12-21T05:00:00Z',
    }

    http.defaults.adapter = async (config) => {
      const method = (config.method ?? 'get').toUpperCase()
      const url = fullUrlOf(config)
      const headers = config.headers as Record<string, unknown> | undefined
      const key = typeof headers?.['Idempotency-Key'] === 'string' ? headers['Idempotency-Key'] : undefined
      calls.push({ method, url, key })

      if (method === 'GET' && url === '/api/inpatient/v1/config/wards/W01/floor-layouts') return okEnvelope(config, [sampleFloor])
      if (method === 'PUT' && url === '/api/inpatient/v1/config/wards/W01/floor-layouts/3F') return okEnvelope(config, sampleFloor)
      if (method === 'GET' && url === '/api/inpatient/v1/config/wards/W01/nurse-zones') return okEnvelope(config, [sampleZone])
      if (method === 'POST' && url === '/api/inpatient/v1/config/wards/W01/nurse-zones') return okEnvelope(config, sampleZone, 201)
      if (method === 'PUT' && url === '/api/inpatient/v1/config/nurse-zones/201') return okEnvelope(config, sampleZone)
      if (method === 'GET' && url === '/api/inpatient/v1/config/rag-docs') return okEnvelope(config, [sampleDoc])
      if (method === 'POST' && url === '/api/inpatient/v1/config/rag-docs') return okEnvelope(config, sampleDoc, 201)
      if (method === 'PUT' && url === '/api/inpatient/v1/config/rag-docs/301') return okEnvelope(config, sampleDoc)
      if (method === 'GET' && url === '/api/inpatient/v1/config/rag-skills') return okEnvelope(config, [sampleSkill])
      if (method === 'POST' && url === '/api/inpatient/v1/config/rag-skills') return okEnvelope(config, sampleSkill, 201)
      if (method === 'PUT' && url === '/api/inpatient/v1/config/rag-skills/401') return okEnvelope(config, sampleSkill)
      throw errEnvelope(config, 404, InpatientErrorCode.NOT_FOUND, 'Unexpected ' + method + ' ' + url)
    }

    const adv = useAdvancedConfig()
    await adv.loadFloorLayouts('W01', '3F')
    await adv.saveFloorLayout('W01', '3F', { layout: { scale: 1 }, active: true })
    await adv.loadNurseZones('W01')
    await adv.createNurseZone('W01', {
      zoneCode: 'A',
      zoneName: 'A区',
      primaryNurseId: '4011',
      allowSoloHighRisk: true,
      status: 'ACTIVE',
      roomIds: ['301'],
    })
    await adv.updateNurseZone('201', {
      zoneCode: 'A',
      zoneName: 'A区',
      primaryNurseId: '4012',
      allowSoloHighRisk: false,
      status: 'ACTIVE',
      roomIds: ['301'],
    })
    await adv.loadRagDocs({ sourceType: 'GUIDELINE', status: 'ACTIVE' })
    await adv.createRagDoc({
      docCode: 'GUIDE-01',
      docTitle: '冠脉指南',
      sourceType: 'GUIDELINE',
      version: '2026.1',
      abstractText: '双联抗血小板规范',
      authorityScore: 0.95,
      ownerDept: '药学部',
      fileId: '700001',
      status: 'ACTIVE',
    })
    await adv.updateRagDoc('301', {
      docCode: 'GUIDE-01',
      docTitle: '冠脉指南',
      sourceType: 'GUIDELINE',
      version: '2026.1',
      abstractText: '双联抗血小板规范',
      authorityScore: 0.95,
      ownerDept: '药学部',
      fileId: '700001',
      status: 'ACTIVE',
    })
    await adv.loadRagSkills()
    await adv.createRagSkill({
      skillCode: 'SKILL-01',
      skillName: '冠脉抗栓技能',
      abstractText: '命中冠脉关键词触发',
      triggerKeywords: ['冠脉'],
      ragScope: { sourceTypes: ['GUIDELINE'] },
      topK: 5,
      minScore: 0.6,
      status: 'ACTIVE',
    })
    await adv.updateRagSkill('401', {
      skillCode: 'SKILL-01',
      skillName: '冠脉抗栓技能',
      abstractText: '命中冠脉关键词触发',
      triggerKeywords: ['冠脉'],
      ragScope: { sourceTypes: ['GUIDELINE'] },
      topK: 5,
      minScore: 0.6,
      status: 'DISABLED',
    })

    const writeCalls = calls.filter((c) => c.method === 'POST' || c.method === 'PUT')
    expect(writeCalls).toHaveLength(7)
    for (const call of writeCalls) {
      expect(call.key).toBeTruthy()
    }

    // 静态安全红线：高级配置前端源码严禁出现 storageUri
    const srcRoot = resolve(__dirname, '..')
    for (const rel of ['api/advancedConfig.ts', 'composables/useAdvancedConfig.ts', 'components/AdvancedConfigPanels.vue']) {
      const content = readFileSync(resolve(srcRoot, rel), 'utf8')
      expect(content).not.toContain('storageUri')
      expect(content).not.toContain('storage_uri')
    }
  })
})
