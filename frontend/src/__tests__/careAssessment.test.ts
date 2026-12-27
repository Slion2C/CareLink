import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { DEFAULT_TIMEOUT_MS, http } from '../api/client'
import * as careAssessmentApi from '../api/careAssessment'
import * as configApi from '../api/config'
import * as encounterApi from '../api/encounters'
import type {
  CareLevelAssessment,
  CareLevelAssessmentOverview,
  ServiceRecommendation,
} from '../api/careAssessment'
import type { CareLevel } from '../api/config'
import { useCareAssessment } from '../composables/useCareAssessment'
import { rolePermissions } from '../composables/useRolePermissions'
import {
  activeCareLevels,
  assessmentEffectiveLabel,
  buildAssessmentBody,
  buildConfirmPayload,
  currentAssessmentSummary,
  isPendingAssessment,
  pendingAssessment,
  pendingAssessmentSummary,
  defaultAssessmentForm,
  formatUnitPrice,
  initCandidateSelections,
  isRecommendationExpired,
  selectedCandidateCount,
  sortAssessmentHistory,
  validateAssessmentForm,
  validateCandidateSelections,
} from '../components/nursing/careAssessment'
import {
  careStageLabel,
  labelOf,
  recommendationEngineLabel,
  serviceCategoryLabel,
} from '../utils/labels'

const envelope = (data: unknown) => ({
  data: { code: 200, message: '成功', data, traceId: 'trace-23', timestamp: '2026-12-25T00:00:00Z' },
  status: 200,
  statusText: 'OK',
  headers: {},
  config: {},
})

const levels: CareLevel[] = [
  { careLevelId: '12', levelCode: 'L2', levelName: '二级护理', levelOrder: 3, dailyFee: 50, status: 'ACTIVE' },
  { careLevelId: '11', levelCode: 'L1', levelName: '一级护理', levelOrder: 2, dailyFee: 80, status: 'ACTIVE' },
  { careLevelId: '13', levelCode: 'L3', levelName: '三级护理', levelOrder: 4, dailyFee: 30, status: 'INACTIVE' },
]

function assessment(overrides: Partial<CareLevelAssessment> = {}): CareLevelAssessment {
  return {
    id: 'a1',
    encounterId: '9001',
    careLevelId: '11',
    careLevelName: '一级护理',
    stage: 'PROGRESSIVE',
    basis: '术后活动受限',
    effectiveDate: '2026-12-25',
    assessorId: 'n1',
    assessorName: '李护士',
    assessedAt: '2026-12-25T01:00:00Z',
    ...overrides,
  }
}

const overview: CareLevelAssessmentOverview = {
  current: assessment(),
  suggestedStage: 'LATE',
  suggestedCareLevelId: '12',
  history: [
    assessment({ id: 'a0', assessedAt: '2026-12-24T01:00:00Z', stage: 'EARLY' }),
    assessment(),
  ],
}

const recommendation: ServiceRecommendation = {
  recommendationId: 'rec-23',
  engine: 'HYBRID',
  generatedAt: '2026-12-25T01:00:00Z',
  expiresAt: '2026-12-25T02:00:00Z',
  candidates: [
    {
      serviceCode: 'SVC-EDU',
      serviceName: '出院宣教',
      category: 'EDUCATION',
      unitPrice: 0,
      unit: '次',
      score: 60,
      reasons: ['临近出院'],
      suggestedFrequency: '每日1次',
    },
    {
      serviceCode: 'SVC-VITAL',
      serviceName: '生命体征监测',
      category: 'MONITORING',
      unitPrice: 25,
      unit: '次',
      score: 95,
      reasons: ['一级护理', '进展期需加密监测'],
      suggestedFrequency: '每4小时1次',
    },
    {
      serviceCode: 'SVC-TURN',
      serviceName: '协助翻身',
      category: 'NURSING',
      unitPrice: 15.5,
      unit: '次',
      score: 80,
      reasons: ['活动受限'],
      suggestedFrequency: '每2小时1次',
    },
  ],
}

describe('care assessment labels (issue #23)', () => {
  it('maps stage/category/engine to Chinese without leaking English codes', () => {
    expect(careStageLabel('EARLY')).toBe('初期')
    expect(careStageLabel('PROGRESSIVE')).toBe('进展期')
    expect(careStageLabel('LATE')).toBe('晚期')
    expect(careStageLabel(null)).toBe('未评估')
    expect(careStageLabel('SOMETHING_ELSE')).toBe('未知分期')
    expect(serviceCategoryLabel('NURSING')).toBe('护理')
    expect(serviceCategoryLabel('TREATMENT')).toBe('治疗')
    expect(serviceCategoryLabel('MONITORING')).toBe('监测')
    expect(serviceCategoryLabel('EDUCATION')).toBe('宣教')
    expect(serviceCategoryLabel('UNKNOWN_CODE')).toBe('其他服务')
    expect(recommendationEngineLabel('HYBRID')).toBe('智能排序')
    expect(recommendationEngineLabel('RULE')).toBe('规则排序')
    // 无候选如实标无候选，不冒充规则排序
    expect(recommendationEngineLabel('NONE')).toBe('无候选')
    expect(recommendationEngineLabel(undefined)).toBe('规则排序')
    // 通用费用语境不受服务分类映射污染
    expect(labelOf('NURSING')).toBe('护理费')
    expect(labelOf('EARLY')).toBe('初期')
  })
})

describe('care assessment pure helpers', () => {
  it('keeps only active care levels sorted by level order', () => {
    expect(activeCareLevels(levels).map((level) => level.careLevelId)).toEqual(['11', '12'])
  })

  it('prefills current assessment over suggestion so blind save cannot downgrade', () => {
    // 当前一级护理·进展期，系统建议二级护理·晚期：预填当前，保存不会被建议降期
    expect(defaultAssessmentForm(overview, levels, '2026-12-25')).toEqual({
      careLevelId: '11',
      stage: 'PROGRESSIVE',
      basis: '',
      effectiveDate: '2026-12-25',
    })
    const noSuggestion: CareLevelAssessmentOverview = {
      current: assessment(),
      suggestedStage: null,
      suggestedCareLevelId: '999',
      history: [],
    }
    const fallback = defaultAssessmentForm(noSuggestion, levels, '2026-12-25')
    expect(fallback.careLevelId).toBe('11')
    expect(fallback.stage).toBe('PROGRESSIVE')
    // 当前级别已停用不在启用字典内：级别回退建议，分期仍沿用当前评估
    const inactiveCurrent: CareLevelAssessmentOverview = {
      ...overview,
      current: assessment({ careLevelId: '13', careLevelName: '三级护理' }),
    }
    const inactiveForm = defaultAssessmentForm(inactiveCurrent, levels, '2026-12-25')
    expect(inactiveForm.careLevelId).toBe('12')
    expect(inactiveForm.stage).toBe('PROGRESSIVE')
  })

  it('prefills system suggestion only when there is no current assessment', () => {
    const noCurrent: CareLevelAssessmentOverview = { ...overview, current: null }
    expect(defaultAssessmentForm(noCurrent, levels, '2026-12-25')).toEqual({
      careLevelId: '12',
      stage: 'LATE',
      basis: '',
      effectiveDate: '2026-12-25',
    })
    expect(defaultAssessmentForm(null, levels, '2026-12-25')).toEqual({
      careLevelId: '11',
      stage: 'EARLY',
      basis: '',
      effectiveDate: '2026-12-25',
    })
  })

  it('validates assessment form and trims body fields', () => {
    const base = { careLevelId: '11', stage: 'EARLY' as const, basis: ' 依据 ', effectiveDate: '2026-12-25' }
    expect(validateAssessmentForm(base)).toBe('')
    expect(validateAssessmentForm({ ...base, careLevelId: '' })).toContain('护理级别')
    expect(validateAssessmentForm({ ...base, basis: '  ' })).toContain('评估依据')
    expect(validateAssessmentForm({ ...base, effectiveDate: '' })).toContain('生效日期')
    expect(buildAssessmentBody(base)).toEqual({
      careLevelId: '11',
      stage: 'EARLY',
      basis: '依据',
      effectiveDate: '2026-12-25',
    })
  })

  it('sorts history newest first and summarizes current assessment', () => {
    expect(sortAssessmentHistory(overview.history).map((item) => item.id)).toEqual(['a1', 'a0'])
    expect(currentAssessmentSummary(overview)).toBe('一级护理 · 进展期')
    expect(currentAssessmentSummary(null)).toBe('尚未评估护理级别')
    expect(currentAssessmentSummary({ ...overview, current: null })).toBe('尚未评估护理级别')
  })

  it('distinguishes pending-effective assessments from current', () => {
    const pending = assessment({
      id: 'a2', careLevelId: '12', careLevelName: '二级护理', stage: 'LATE',
      effectiveDate: '2026-12-28', assessedAt: '2026-12-25T02:00:00Z', pendingEffective: true,
    })
    const withPending: CareLevelAssessmentOverview = {
      ...overview, pending, history: [pending, ...overview.history],
    }
    // 当前仍是已生效的一级，待生效单独摘要，不混入当前
    expect(currentAssessmentSummary(withPending)).toBe('一级护理 · 进展期')
    expect(pendingAssessment(withPending, '2026-12-25')?.id).toBe('a2')
    expect(pendingAssessmentSummary(withPending, '2026-12-25'))
      .toBe('待生效：二级护理 · 晚期（2026-12-28 生效）')
    expect(isPendingAssessment(pending, '2026-12-25')).toBe(true)
    expect(assessmentEffectiveLabel(pending, '2026-12-25')).toBe('待生效')
    expect(assessmentEffectiveLabel(overview.current!, '2026-12-25')).toBe('已生效')
    // 旧接口无 pendingEffective/pending：按生效日期兜底识别最近的未来评估
    const legacyPending = { ...pending, pendingEffective: undefined }
    const legacy: CareLevelAssessmentOverview = {
      ...overview, history: [legacyPending, ...overview.history],
    }
    expect(isPendingAssessment(legacyPending, '2026-12-25')).toBe(true)
    expect(pendingAssessment(legacy, '2026-12-25')?.id).toBe('a2')
    expect(pendingAssessment(overview, '2026-12-25')).toBeNull()
    expect(pendingAssessmentSummary(overview, '2026-12-25')).toBe('')
    // 只有待生效、无当前：当前摘要不冒充待生效级别
    expect(currentAssessmentSummary({ ...withPending, current: null })).toBe('尚未评估护理级别')
  })

  it('initializes candidates by score desc, builds confirm payload from checked non-ignored only', () => {
    const selections = initCandidateSelections(recommendation.candidates)
    expect(selections.map((item) => item.candidate.serviceCode))
      .toEqual(['SVC-VITAL', 'SVC-TURN', 'SVC-EDU'])
    expect(selections.every((item) => item.selected && !item.ignored)).toBe(true)
    expect(selections[0].frequency).toBe('每4小时1次')

    selections[0].frequency = ' 每2小时1次 '
    selections[1].ignored = true
    selections[2].selected = false
    expect(selectedCandidateCount(selections)).toBe(1)
    expect(buildConfirmPayload('rec-23', selections)).toEqual({
      recommendationId: 'rec-23',
      items: [{ serviceCode: 'SVC-VITAL', frequency: '每2小时1次' }],
    })
  })

  it('validates candidate selections: at least one chosen with frequency', () => {
    const selections = initCandidateSelections(recommendation.candidates)
    expect(validateCandidateSelections(selections)).toBe('')
    selections.forEach((item) => { item.ignored = true })
    expect(validateCandidateSelections(selections)).toContain('至少勾选一项')
    selections[0].ignored = false
    selections[0].frequency = ' '
    expect(validateCandidateSelections(selections)).toContain('生命体征监测')
  })

  it('formats unit price and detects expired recommendation', () => {
    expect(formatUnitPrice(25, '次')).toBe('¥25.00/次')
    expect(formatUnitPrice(0, '次')).toBe('¥0.00/次')
    expect(formatUnitPrice(null, '次')).toBe('—')
    expect(isRecommendationExpired('2026-12-25T02:00:00Z', new Date('2026-12-25T01:00:00Z'))).toBe(false)
    expect(isRecommendationExpired('2026-12-25T02:00:00Z', new Date('2026-12-25T02:00:01Z'))).toBe(true)
    expect(isRecommendationExpired(null)).toBe(false)
    expect(isRecommendationExpired('not-a-date')).toBe(false)
  })
})

describe('care assessment api encapsulation', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('calls contract paths with idempotency headers on writes', async () => {
    const get = vi.spyOn(http, 'get').mockResolvedValue(envelope(overview) as never)
    const post = vi.spyOn(http, 'post')
      .mockResolvedValueOnce(envelope(assessment()) as never)
      .mockResolvedValueOnce(envelope(recommendation) as never)
      .mockResolvedValueOnce(envelope({ createdTaskIds: ['t1'], createdCount: 1 }) as never)

    await careAssessmentApi.fetchCareLevelAssessments('9001')
    // 分接口超时预算：普通接口带默认超时配置。
    expect(get).toHaveBeenCalledWith('/encounters/9001/care-level-assessments', { timeout: DEFAULT_TIMEOUT_MS })

    const body = { careLevelId: '11', stage: 'LATE' as const, basis: '依据', effectiveDate: '2026-12-25' }
    await careAssessmentApi.createCareLevelAssessment('9001', body, 'key-assess-1')
    expect(post).toHaveBeenNthCalledWith(
      1,
      '/encounters/9001/care-level-assessments',
      body,
      expect.objectContaining({
        headers: expect.objectContaining({ 'Idempotency-Key': 'key-assess-1' }),
      }),
    )

    await careAssessmentApi.generateServiceRecommendations('9001', 'key-gen-1')
    expect(post).toHaveBeenNthCalledWith(
      2,
      '/encounters/9001/service-recommendations',
      {},
      expect.objectContaining({
        headers: expect.objectContaining({ 'Idempotency-Key': 'key-gen-1' }),
      }),
    )

    const confirmBody = {
      recommendationId: 'rec-23',
      items: [{ serviceCode: 'SVC-VITAL', frequency: '每4小时1次' }],
    }
    const result = await careAssessmentApi.confirmServiceRecommendations('9001', confirmBody, 'key-confirm-1')
    expect(post).toHaveBeenNthCalledWith(
      3,
      '/encounters/9001/service-recommendations/confirm',
      confirmBody,
      expect.objectContaining({
        headers: expect.objectContaining({ 'Idempotency-Key': 'key-confirm-1' }),
      }),
    )
    expect(result.createdCount).toBe(1)
  })
})

describe('useCareAssessment composable', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
  })

  it('loads ward inpatients and care level dictionary, defaults to first patient', async () => {
    vi.spyOn(encounterApi, 'fetchEncounters').mockResolvedValue({
      items: [{
        encounterId: '9001',
        inpatientNo: 'ZY202612250001',
        applicationId: '101',
        patientId: '10001',
        status: 'IN_HOSPITAL',
        admittingDepartmentId: '1001',
        wardId: '501',
        admissionType: 'OUTPATIENT',
        version: 1,
        createdAt: '2026-12-25T01:00:00Z',
      }],
      page: 1,
      size: 50,
      total: 1,
      pages: 1,
    })
    const fetchLevels = vi.spyOn(configApi, 'fetchCareLevels').mockResolvedValue(levels)

    const care = useCareAssessment()
    await care.loadPatients('501')
    await care.loadCareLevels()
    await care.loadCareLevels()

    expect(encounterApi.fetchEncounters).toHaveBeenCalledWith({
      status: 'IN_HOSPITAL',
      wardId: '501',
      page: 1,
      size: 50,
    })
    expect(care.selectedEncounterId.value).toBe('9001')
    expect(care.careLevels.value).toHaveLength(3)
    expect(fetchLevels).toHaveBeenCalledTimes(1)
  })

  it('submits assessment with stable key and refreshes overview', async () => {
    vi.spyOn(careAssessmentApi, 'fetchCareLevelAssessments').mockResolvedValue(overview)
    const create = vi.spyOn(careAssessmentApi, 'createCareLevelAssessment')
      .mockResolvedValue(assessment({ stage: 'LATE' }))

    const care = useCareAssessment()
    care.selectPatient('9001')
    const body = { careLevelId: '12', stage: 'LATE' as const, basis: '病情加重', effectiveDate: '2026-12-25' }
    await care.submitAssessment('9001', body)

    expect(create).toHaveBeenCalledWith('9001', body, expect.any(String))
    expect((create.mock.calls[0][2] as string).length).toBeGreaterThan(0)
    expect(care.overview.value?.suggestedStage).toBe('LATE')
    expect(care.saving.value).toBe(false)
  })

  it('generates then confirms recommendation and clears it after success', async () => {
    vi.spyOn(careAssessmentApi, 'generateServiceRecommendations').mockResolvedValue(recommendation)
    const confirm = vi.spyOn(careAssessmentApi, 'confirmServiceRecommendations')
      .mockResolvedValue({ createdTaskIds: ['t1', 't2'], createdCount: 2 })

    const care = useCareAssessment()
    care.selectPatient('9001')
    await care.generateRecommendation('9001')
    expect(care.recommendation.value?.recommendationId).toBe('rec-23')

    const payload = buildConfirmPayload(
      'rec-23',
      initCandidateSelections(recommendation.candidates).slice(0, 2),
    )
    const result = await care.confirmRecommendation('9001', payload)
    expect(confirm).toHaveBeenCalledWith('9001', payload, expect.any(String))
    expect(result.createdCount).toBe(2)
    expect(care.recommendation.value).toBeNull()
  })

  it('only nurse and head nurse can manage care assessment', () => {
    expect(rolePermissions(['NURSE']).canManageCareAssessment).toBe(true)
    expect(rolePermissions(['HEAD_NURSE']).canManageCareAssessment).toBe(true)
    expect(rolePermissions(['RESIDENT']).canManageCareAssessment).toBe(false)
    expect(rolePermissions(['QC_OFFICER']).canManageCareAssessment).toBe(false)
    expect(rolePermissions(['ADMIN']).canManageCareAssessment).toBe(false)
    expect(rolePermissions(['NURSE', 'ADMIN']).canManageCareAssessment).toBe(false)
  })

  it('only inpatient doctors get the order-page service recommendation entry', () => {
    expect(rolePermissions(['RESIDENT']).canDoctorServiceRecommendation).toBe(true)
    expect(rolePermissions(['ATTENDING']).canDoctorServiceRecommendation).toBe(true)
    expect(rolePermissions(['CHIEF']).canDoctorServiceRecommendation).toBe(true)
    expect(rolePermissions(['NURSE']).canDoctorServiceRecommendation).toBe(false)
    expect(rolePermissions(['HEAD_NURSE']).canDoctorServiceRecommendation).toBe(false)
    expect(rolePermissions(['DOCTOR']).canDoctorServiceRecommendation).toBe(false)
    expect(rolePermissions(['QC_OFFICER']).canDoctorServiceRecommendation).toBe(false)
    expect(rolePermissions(['ADMIN']).canDoctorServiceRecommendation).toBe(false)
    expect(rolePermissions(['RESIDENT', 'ADMIN']).canDoctorServiceRecommendation).toBe(false)
  })

  it('panel exposes entries and Chinese labels without raw codes or internal ids on UI', () => {
    const panel = readFileSync(
      resolve(__dirname, '../components/nursing/CareAssessmentPanel.vue'),
      'utf-8',
    )
    expect(panel).toContain('护理评估')
    expect(panel).toContain('服务推荐')
    expect(panel).toContain('评估历史')
    expect(panel).toContain('careStageLabel(item.stage)')
    // 有当前评估时系统建议仅作提示文案，无评估时才说明已预填
    expect(panel).toContain('仅供参考，表单已预填当前评估')
    expect(panel).toContain('（已预填，可调整）')
    expect(panel).not.toMatch(/\{\{\s*item\.stage\s*\}\}/)
    expect(panel).not.toContain('patientId')
    // 护理面板复用共享抽屉，不再自带抽屉实现
    expect(panel).toContain('<ServiceRecommendationDrawer')
    expect(panel).not.toContain('<el-drawer')

    const drawer = readFileSync(
      resolve(__dirname, '../components/nursing/ServiceRecommendationDrawer.vue'),
      'utf-8',
    )
    expect(drawer).toContain('按病情服务推荐')
    expect(drawer).toContain('忽略此项')
    expect(drawer).toContain('确认生成护理任务')
    expect(drawer).toContain('serviceCategoryLabel(item.candidate.category)')
    expect(drawer).toContain('recommendationEngineLabel(care.recommendation.value.engine)')
    // 无候选时不显示排序来源
    expect(drawer).toContain("care.recommendation.value.engine !== 'NONE'")
    expect(drawer).not.toMatch(/\{\{\s*item\.candidate\.serviceCode/)
    expect(drawer).not.toContain('patientId')

    const view = readFileSync(resolve(__dirname, '../views/NursingWorkbenchView.vue'), 'utf-8')
    expect(view).toContain('v-if="canManageCareAssessment"')
    expect(view).toContain('@tasks-created="applyFilter"')
  })

  it('order page gives doctors a lightweight entry reusing the shared drawer', () => {
    const orders = readFileSync(
      resolve(__dirname, '../views/OrderManagementView.vue'),
      'utf-8',
    )
    expect(orders).toContain('按病情服务推荐')
    expect(orders).toContain('v-if="canDoctorServiceRecommendation"')
    expect(orders).toContain('<ServiceRecommendationDrawer')
    expect(orders).toContain(':encounter-id="orders.selectedEncounterId.value"')
    // 未选中患者时入口禁用
    expect(orders).toContain(':disabled="!orders.selectedEncounterId.value"')
  })
})
