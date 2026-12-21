import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError, http, resetApiClientForTests } from '../api/client'
import * as safetyApi from '../api/clinicalSafety'
import type { CriticalValueAlert, HandoverReport } from '../api/clinicalSafety'
import * as advancedConfigApi from '../api/advancedConfig'
import type {
  NurseZone,
  RagKnowledgeDoc,
  RagSkill,
  RagSkillRequest,
  WardFloorLayout,
} from '../api/advancedConfig'
import {
  parseJsonObjectText,
  parseJsonScopeText,
  useAdvancedConfig,
} from '../composables/useAdvancedConfig'
import { extractAllergyWarnings, useClinicalSafety } from '../composables/useClinicalSafety'
import { InpatientErrorCode } from '../types/api'

function deferred<T>() {
  let resolve: (value: T) => void = () => undefined
  let reject: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolve = done
    reject = fail
  })
  return { promise, resolve, reject }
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
    items: [],
    ...overrides,
  }
}

function sampleFloor(wardId: string, layoutId: string): WardFloorLayout {
  return {
    layoutId,
    wardId,
    floorCode: '3F',
    layoutVersion: 1,
    layout: { scale: 1, rooms: [] },
    active: true,
    updatedBy: '9001',
    createdAt: '2026-12-21T05:00:00Z',
    updatedAt: '2026-12-21T05:00:00Z',
  }
}

function sampleZone(wardId: string, zoneId: string): NurseZone {
  return {
    zoneId,
    wardId,
    zoneCode: 'A',
    zoneName: 'A区',
    primaryNurseId: null,
    primaryNurseName: null,
    allowSoloHighRisk: false,
    status: 'ACTIVE',
    rooms: [{ roomId: '301', roomNo: '301' }],
    createdAt: '2026-12-21T05:00:00Z',
    updatedAt: '2026-12-21T05:00:00Z',
  }
}

function sampleDoc(wardId: string, docId: string): RagKnowledgeDoc {
  return {
    docId,
    docCode: `DOC-${wardId}`,
    docTitle: '冠脉指南',
    sourceType: 'GUIDELINE',
    version: '2026.1',
    abstractText: '摘要',
    departmentScope: '心内科',
    icdCodes: ['I20.0'],
    riskTags: ['抗栓'],
    authorityScore: 0.9,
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
}

function sampleSkill(skillId: string): RagSkill {
  return {
    skillId,
    skillCode: `SKILL-${skillId}`,
    skillName: '冠脉抗栓技能',
    abstractText: '命中冠脉关键词触发',
    triggerKeywords: ['冠脉'],
    ragScope: { sourceTypes: ['GUIDELINE'] },
    topK: 5,
    minScore: null,
    status: 'ACTIVE',
    maintainedBy: '9001',
    createdAt: '2026-12-21T05:00:00Z',
    updatedAt: '2026-12-21T05:00:00Z',
  }
}

function apiError(code: number, message: string): ApiError {
  return new ApiError({
    code,
    message,
    traceId: 'tr-race',
    timestamp: '2026-12-21T05:00:00Z',
  })
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.restoreAllMocks()
})

afterEach(() => {
  vi.restoreAllMocks()
  resetApiClientForTests()
  http.defaults.adapter = undefined
  http.defaults.baseURL = '/api/inpatient/v1'
})

describe('Wave 6 Clinical Safety & Advanced Config concurrency races (T6B-2)', () => {
  it('drops stale alert and handover responses after rapid ward or shift switching', async () => {
    const w01 = deferred<void>()
    const w02 = deferred<void>()
    vi.spyOn(safetyApi, 'listCriticalValues').mockImplementation(async (wardId) => {
      if (wardId === 'W01') {
        await w01.promise
        return [sampleAlert({ alertId: 'W01-A', alertNo: 'W01' })]
      }
      await w02.promise
      return [sampleAlert({ alertId: 'W02-A', alertNo: 'W02' })]
    })

    const day = deferred<void>()
    const night = deferred<void>()
    vi.spyOn(safetyApi, 'getHandoverReport').mockImplementation(async (wardId, query) => {
      if (query?.shiftCode === 'DAY') {
        await day.promise
        return sampleHandover({ wardId, shiftCode: 'DAY', patientCount: 1 })
      }
      await night.promise
      return sampleHandover({ wardId, shiftCode: 'NIGHT', patientCount: 9 })
    })

    const safety = useClinicalSafety()
    const firstAlerts = safety.loadAlerts('W01')
    await vi.waitFor(() => expect(safetyApi.listCriticalValues).toHaveBeenCalledWith('W01', undefined))
    const secondAlerts = safety.loadAlerts('W02')
    await vi.waitFor(() => expect(safetyApi.listCriticalValues).toHaveBeenCalledWith('W02', undefined))

    w02.resolve()
    await secondAlerts
    expect(safety.alerts.value.map((item) => item.alertId)).toEqual(['W02-A'])
    w01.resolve()
    await firstAlerts
    expect(safety.alerts.value.map((item) => item.alertId)).toEqual(['W02-A'])

    const firstHandover = safety.loadHandover('W01', { shiftCode: 'DAY', date: '2026-12-21' })
    await vi.waitFor(() => expect(safetyApi.getHandoverReport).toHaveBeenCalledWith('W01', {
      shiftCode: 'DAY',
      date: '2026-12-21',
    }))
    const secondHandover = safety.loadHandover('W01', { shiftCode: 'NIGHT', date: '2026-12-21' })
    await vi.waitFor(() => expect(safetyApi.getHandoverReport).toHaveBeenCalledWith('W01', {
      shiftCode: 'NIGHT',
      date: '2026-12-21',
    }))

    night.resolve()
    await secondHandover
    expect(safety.handover.value?.shiftCode).toBe('NIGHT')
    expect(safety.handover.value?.patientCount).toBe(9)
    day.resolve()
    await firstHandover
    expect(safety.handover.value?.shiftCode).toBe('NIGHT')
    expect(safety.handover.value?.patientCount).toBe(9)
  })

  it('discards late responses after dispose instead of writing state', async () => {
    const pendingAlerts = deferred<void>()
    const pendingHandover = deferred<void>()
    vi.spyOn(safetyApi, 'listCriticalValues').mockImplementation(async () => {
      await pendingAlerts.promise
      return [sampleAlert({ alertId: 'late-alert' })]
    })
    vi.spyOn(safetyApi, 'getHandoverReport').mockImplementation(async () => {
      await pendingHandover.promise
      return sampleHandover({ patientCount: 8 })
    })

    const safety = useClinicalSafety()
    const alertPromise = safety.loadAlerts('W01')
    const handoverPromise = safety.loadHandover('W01', { shiftCode: 'DAY' })
    await vi.waitFor(() => expect(safetyApi.listCriticalValues).toHaveBeenCalledTimes(1))
    await vi.waitFor(() => expect(safetyApi.getHandoverReport).toHaveBeenCalledTimes(1))

    safety.dispose()
    pendingAlerts.resolve()
    pendingHandover.resolve()
    await Promise.all([alertPromise, handoverPromise])

    expect(safety.alerts.value).toEqual([])
    expect(safety.handover.value).toBeNull()
    expect(safety.loadingAlerts.value).toBe(false)
    expect(safety.loadingHandover.value).toBe(false)
  })

  it('does not overwrite the new ward alerts or error when an old ward ack settles after switching', async () => {
    const w02Rows = [sampleAlert({ alertId: 'W02-A', alertNo: 'W02', version: 5 })]
    const listSpy = vi.spyOn(safetyApi, 'listCriticalValues').mockImplementation(async (wardId) => {
      if (wardId === 'W01') {
        return [sampleAlert({ alertId: 'W01-A', alertNo: 'W01', version: 0 })]
      }
      return w02Rows
    })
    const pendingConflict = deferred<CriticalValueAlert>()
    const pendingSuccess = deferred<CriticalValueAlert>()
    let ackImpl = () => pendingConflict.promise
    vi.spyOn(safetyApi, 'ackCriticalValue').mockImplementation(() => ackImpl())

    const safety = useClinicalSafety()
    await safety.loadAlerts('W01', { status: 'UNACKED' })
    const ackPromise = safety.ackAlert('W01', 'W01-A', { actionNote: '处置说明', version: 0 })
    await vi.waitFor(() => expect(safetyApi.ackCriticalValue).toHaveBeenCalledTimes(1))
    await safety.loadAlerts('W02', { status: 'UNACKED' })
    expect(safety.alerts.value.map((item) => item.alertId)).toEqual(['W02-A'])

    pendingConflict.reject(apiError(InpatientErrorCode.VERSION_CONFLICT, '危急值已被其他人更新，请刷新'))
    await expect(ackPromise).rejects.toThrow('危急值已被其他人更新')
    expect(safety.alerts.value.map((item) => item.alertId)).toEqual(['W02-A'])
    expect(safety.errorMessage.value).toBe('')
    expect(listSpy).toHaveBeenCalledTimes(2)
    expect(listSpy.mock.calls.map((call) => call[0])).toEqual(['W01', 'W02'])

    // 旧病区签收成功同样不得把旧记录插入/覆盖新病区列表
    ackImpl = () => pendingSuccess.promise
    await safety.loadAlerts('W01', { status: 'UNACKED' })
    const oldAck = safety.ackAlert('W01', 'W01-A', { actionNote: '处置成功', version: 1 })
    await vi.waitFor(() => expect(safetyApi.ackCriticalValue).toHaveBeenCalledTimes(2))
    await safety.loadAlerts('W02', { status: 'UNACKED' })
    pendingSuccess.resolve(sampleAlert({
      alertId: 'W01-A',
      alertNo: 'W01',
      status: 'ACKED',
      linkedEmrRecordId: '8801',
      version: 2,
    }))
    await oldAck
    expect(safety.alerts.value.map((item) => item.alertId)).toEqual(['W02-A'])
  })

  it('does not pollute current advanced-config lists when a write settles after ward or filter switch', async () => {
    const adv = useAdvancedConfig()

    const floorSave = deferred<WardFloorLayout>()
    const floorSpy = vi.spyOn(advancedConfigApi, 'listFloorLayouts')
      .mockResolvedValueOnce([sampleFloor('W01', '101')])
      .mockResolvedValueOnce([sampleFloor('W02', '202')])
    vi.spyOn(advancedConfigApi, 'saveFloorLayout').mockImplementation(async () => floorSave.promise)
    await adv.loadFloorLayouts('W01', '3F')
    const floorWrite = adv.saveFloorLayout('W01', '3F', { layout: { scale: 2 }, active: true })
    await vi.waitFor(() => expect(advancedConfigApi.saveFloorLayout).toHaveBeenCalledTimes(1))
    await adv.loadFloorLayouts('W02', '3F')
    floorSave.resolve(sampleFloor('W01', '102'))
    await floorWrite
    expect(adv.floorLayouts.value.map((item) => item.wardId)).toEqual(['W02'])
    expect(floorSpy).toHaveBeenCalledTimes(2)

    const zoneSave = deferred<NurseZone>()
    vi.spyOn(advancedConfigApi, 'listNurseZones')
      .mockResolvedValueOnce([sampleZone('W01', 'Z1')])
      .mockResolvedValueOnce([sampleZone('W02', 'Z2')])
    vi.spyOn(advancedConfigApi, 'createNurseZone').mockImplementation(async () => zoneSave.promise)
    await adv.loadNurseZones('W01')
    const zoneWrite = adv.createNurseZone('W01', {
      zoneCode: 'A',
      zoneName: 'A区',
      allowSoloHighRisk: false,
      status: 'ACTIVE',
      roomIds: [],
    })
    await vi.waitFor(() => expect(advancedConfigApi.createNurseZone).toHaveBeenCalledTimes(1))
    await adv.loadNurseZones('W02')
    zoneSave.resolve(sampleZone('W01', 'Z3'))
    await zoneWrite
    expect(adv.nurseZones.value.map((item) => item.zoneId)).toEqual(['Z2'])

    const docSave = deferred<RagKnowledgeDoc>()
    vi.spyOn(advancedConfigApi, 'listRagDocs')
      .mockResolvedValueOnce([sampleDoc('W01', 'DOC-1')])
      .mockResolvedValueOnce([sampleDoc('W02', 'DOC-2')])
    vi.spyOn(advancedConfigApi, 'createRagDoc').mockImplementation(async () => docSave.promise)
    await adv.loadRagDocs({ sourceType: 'GUIDELINE' })
    const docWrite = adv.createRagDoc({
      docCode: 'GUIDE-01',
      docTitle: '冠脉指南',
      sourceType: 'GUIDELINE',
      version: '2026.1',
      abstractText: '摘要',
      authorityScore: 0.9,
      ownerDept: '药学部',
      fileId: '700001',
      status: 'ACTIVE',
    })
    await vi.waitFor(() => expect(advancedConfigApi.createRagDoc).toHaveBeenCalledTimes(1))
    await adv.loadRagDocs({ sourceType: 'DRUG_KB' })
    docSave.resolve(sampleDoc('W01', 'DOC-3'))
    await docWrite
    expect(adv.ragDocs.value.map((item) => item.docId)).toEqual(['DOC-2'])

    const skillSave = deferred<RagSkill>()
    vi.spyOn(advancedConfigApi, 'listRagSkills')
      .mockResolvedValueOnce([sampleSkill('S1')])
      .mockResolvedValueOnce([sampleSkill('S2')])
    vi.spyOn(advancedConfigApi, 'createRagSkill').mockImplementation(async () => skillSave.promise)
    await adv.loadRagSkills()
    const skillWrite = adv.createRagSkill({
      skillCode: 'SKILL-01',
      skillName: '冠脉抗栓技能',
      abstractText: '命中冠脉关键词触发',
      triggerKeywords: ['冠脉'],
      ragScope: { sourceTypes: ['GUIDELINE'] },
      topK: 5,
      minScore: null,
      status: 'ACTIVE',
    })
    await vi.waitFor(() => expect(advancedConfigApi.createRagSkill).toHaveBeenCalledTimes(1))
    await adv.loadRagSkills()
    skillSave.resolve(sampleSkill('S3'))
    await skillWrite
    expect(adv.ragSkills.value.map((item) => item.skillId)).toEqual(['S2'])
  })

  it('uses configured http.defaults.baseURL for L-01 and I-16 requests', async () => {
    http.defaults.baseURL = 'https://api.example.test/gateway/inpatient/v1'
    const requested: string[] = []
    http.defaults.adapter = async (config) => {
      const base = (config.baseURL ?? '').replace(/\/+$/, '')
      const path = config.url ?? ''
      const url = /^https?:\/\//i.test(path)
        ? path
        : `${base}${path.startsWith('/') ? '' : '/'}${path}`
      requested.push(url)
      return {
        data: {
          code: 200,
          message: '成功',
          data: [],
          traceId: 'tr-base-url',
          timestamp: '2026-12-21T05:00:00Z',
        },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      }
    }
    await safetyApi.listCriticalValues('W01', { status: 'UNACKED' })
    await advancedConfigApi.listFloorLayouts('W01', '3F')
    expect(requested).toEqual([
      'https://api.example.test/gateway/inpatient/v1/wards/W01/critical-values',
      'https://api.example.test/gateway/inpatient/v1/config/wards/W01/floor-layouts',
    ])
  })

  it('recognizes backend Chinese allergy markers for SBAR warnings', () => {
    expect(extractAllergyWarnings({
      highRiskFlags: ['过敏史未知', 'CRITICAL_VALUE'],
      situation: '301-01床，不稳定型心绞痛',
      background: '在院第 2 天',
    })).toEqual(['过敏史未知'])
    expect(extractAllergyWarnings({
      highRiskFlags: [],
      situation: '301-01床，过敏史未获取',
      background: '在院第 1 天',
    })).toEqual(['过敏史未获取'])
    expect(extractAllergyWarnings({
      highRiskFlags: ['ALLERGY_UNAVAILABLE'],
      situation: '',
      background: '',
    })).toEqual(['过敏史未获取'])
    expect(extractAllergyWarnings({
      highRiskFlags: ['ALLERGY_UNKNOWN'],
      situation: '',
      background: '',
    })).toEqual(['过敏史未知'])
  })

  it('reuses the idempotency key for identical retries, refreshes on 50005/50007 and preserves the conflict message', async () => {
    let listedVersion = 0
    vi.spyOn(safetyApi, 'listCriticalValues').mockImplementation(async () => {
      const version = listedVersion
      listedVersion += 1
      return [sampleAlert({ version })]
    })
    const keys: string[] = []
    let attempt = 0
    vi.spyOn(safetyApi, 'ackCriticalValue').mockImplementation(async (_alertId, payload, key) => {
      keys.push(key)
      attempt += 1
      if (attempt === 1) {
        throw apiError(InpatientErrorCode.STATE_CONFLICT, '危急值状态已变更')
      }
      if (attempt === 2) {
        throw apiError(InpatientErrorCode.VERSION_CONFLICT, '危急值已被其他人更新')
      }
      return sampleAlert({
        status: 'ACKED',
        actionNote: payload.actionNote,
        linkedEmrRecordId: '8801',
        version: payload.version,
      })
    })

    const safety = useClinicalSafety()
    await safety.loadAlerts('W01', { status: 'UNACKED' })
    const payload = { actionNote: '已静推葡萄糖酸钙并复查电解质', version: 0 }

    await expect(safety.ackAlert('W01', '7001', payload)).rejects.toThrow('危急值状态已变更')
    expect(safety.errorMessage.value).toContain('危急值状态已变更')
    expect(safety.errorMessage.value).toContain('刷新')
    expect(safety.alerts.value[0]?.version).toBe(1)

    await expect(safety.ackAlert('W01', '7001', payload)).rejects.toThrow('危急值已被其他人更新')
    expect(safety.errorMessage.value).toContain('危急值已被其他人更新')
    expect(safety.errorMessage.value).toContain('刷新')
    expect(safety.alerts.value[0]?.version).toBe(2)
    expect(keys[0]).toBeTruthy()
    expect(keys[1]).toBe(keys[0])

    const acked = await safety.ackAlert('W01', '7001', payload)
    expect(acked.status).toBe('ACKED')
    expect(acked.linkedEmrRecordId).toBe('8801')
    expect(keys[2]).toBe(keys[0])

    await safety.ackAlert('W01', '7001', payload)
    expect(keys[3]).not.toBe(keys[0])
  })

  it('blocks stale advanced-config ward responses and invalid JSON before any write', async () => {
    const w01 = deferred<void>()
    const w02 = deferred<void>()
    vi.spyOn(advancedConfigApi, 'listFloorLayouts').mockImplementation(async (wardId) => {
      if (wardId === 'W01') {
        await w01.promise
        return [sampleFloor('W01', '101')]
      }
      await w02.promise
      return [sampleFloor('W02', '202')]
    })

    const adv = useAdvancedConfig()
    const first = adv.loadFloorLayouts('W01', '3F')
    await vi.waitFor(() => expect(advancedConfigApi.listFloorLayouts).toHaveBeenCalledWith('W01', '3F'))
    const second = adv.loadFloorLayouts('W02', '3F')
    await vi.waitFor(() => expect(advancedConfigApi.listFloorLayouts).toHaveBeenCalledWith('W02', '3F'))

    w02.resolve()
    await second
    expect(adv.floorLayouts.value.map((item) => item.wardId)).toEqual(['W02'])
    w01.resolve()
    await first
    expect(adv.floorLayouts.value.map((item) => item.wardId)).toEqual(['W02'])

    const saveFloorSpy = vi.spyOn(advancedConfigApi, 'saveFloorLayout')
    await expect(adv.saveFloorLayout('W02', '3F', {
      layout: {} as Record<string, unknown>,
      active: true,
    })).rejects.toThrow()
    expect(saveFloorSpy).not.toHaveBeenCalled()

    const createSkillSpy = vi.spyOn(advancedConfigApi, 'createRagSkill')
    const invalidSkill: RagSkillRequest = {
      skillCode: 'SKILL-01',
      skillName: '冠脉抗栓技能',
      abstractText: '命中冠脉关键词触发',
      triggerKeywords: ['冠脉'],
      ragScope: [] as unknown[],
      topK: 5,
      minScore: null,
      status: 'ACTIVE',
    }
    await expect(adv.createRagSkill(invalidSkill)).rejects.toThrow()
    expect(createSkillSpy).not.toHaveBeenCalled()

    expect(parseJsonObjectText('{bad').error).toContain('合法 JSON')
    expect(parseJsonObjectText('[]').error).toContain('JSON 对象')
    expect(parseJsonObjectText('{}').error).toContain('空对象')
    expect(parseJsonObjectText('{"scale":1}').value).toEqual({ scale: 1 })

    expect(parseJsonScopeText('{bad').error).toContain('合法 JSON')
    expect(parseJsonScopeText('[]').error).toContain('不能为空')
    expect(parseJsonScopeText('{}').error).toContain('空对象')
    expect(parseJsonScopeText('["GUIDELINE"]').value).toEqual(['GUIDELINE'])
    expect(parseJsonScopeText('{"sourceTypes":["GUIDELINE"]}').value).toEqual({
      sourceTypes: ['GUIDELINE'],
    })
  })

  it('reuses idempotency keys on failed advanced-config writes and resets after success', async () => {
    const keys: string[] = []
    let attempt = 0
    vi.spyOn(advancedConfigApi, 'createRagSkill').mockImplementation(async (payload, key) => {
      keys.push(key)
      attempt += 1
      if (attempt === 1) {
        throw apiError(InpatientErrorCode.STATE_CONFLICT, 'Skill 编码已存在')
      }
      return {
        skillId: '401',
        skillCode: payload.skillCode,
        skillName: payload.skillName,
        abstractText: payload.abstractText,
        triggerKeywords: payload.triggerKeywords,
        ragScope: payload.ragScope,
        topK: payload.topK ?? 5,
        minScore: payload.minScore ?? null,
        status: payload.status,
        maintainedBy: '9001',
        createdAt: '2026-12-21T05:00:00Z',
        updatedAt: '2026-12-21T05:00:00Z',
      }
    })

    const adv = useAdvancedConfig()
    const payload: RagSkillRequest = {
      skillCode: 'SKILL-01',
      skillName: '冠脉抗栓技能',
      abstractText: '命中冠脉关键词触发',
      triggerKeywords: ['冠脉'],
      ragScope: { sourceTypes: ['GUIDELINE'] },
      topK: 5,
      minScore: 0.6,
      status: 'ACTIVE',
    }

    await expect(adv.createRagSkill(payload)).rejects.toThrow('Skill 编码已存在')
    expect(adv.errorMessage.value).toContain('Skill 编码已存在')
    await adv.createRagSkill(payload)
    expect(keys[1]).toBe(keys[0])

    await adv.createRagSkill(payload)
    expect(keys[2]).not.toBe(keys[0])
  })
})
