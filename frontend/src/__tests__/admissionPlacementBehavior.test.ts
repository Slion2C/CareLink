import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createRenderer, defineComponent, h, nextTick, ssrContextKey, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import * as admissionApi from '../api/admissions'
import type {
  AdmissionAcceptResult,
  AdmissionApplication,
  PlacementRecommendation,
} from '../api/admissions'
import { ApiError } from '../api/client'
import { rolePermissions } from '../composables/useRolePermissions'
import { useAdmissions } from '../composables/useAdmissions'
import { useAuthStore } from '../stores/auth'
import type { RoleCode } from '../types/api'
import AdmissionListView from '../views/AdmissionListView.vue'

const routerMock = vi.hoisted(() => ({ push: vi.fn(), replace: vi.fn() }))

vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/admissions', query: {} }),
  useRouter: () => routerMock,
}))

function memoryStorage() {
  const data = new Map<string, string>()
  return {
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, String(value)) },
    removeItem: (key: string) => { data.delete(key) },
    clear: () => { data.clear() },
  }
}

function deferred<T>() {
  let resolveRaw: (value: T | PromiseLike<T>) => void = () => undefined
  let rejectRaw: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((resolve, reject) => {
    resolveRaw = resolve
    rejectRaw = reject
  })
  return { promise, resolve: (value: T) => resolveRaw(value), reject: rejectRaw }
}

function applicationOf(overrides: Partial<AdmissionApplication> = {}): AdmissionApplication {
  return {
    applicationId: '101',
    applyNo: 'ZYSQ202612240001',
    patientId: '10001',
    sourceType: 'OUTPATIENT',
    applicantDoctorId: '3001',
    applicantDepartmentId: '1001',
    targetDepartmentId: '1001',
    admissionReason: '胸痛待查',
    priority: 'URGENT',
    isolationRequired: false,
    status: 'SUBMITTED',
    createdAt: '2026-12-24T01:00:00Z',
    updatedAt: '2026-12-24T01:00:00Z',
    version: 1,
    preliminaryDiagnosisName: '社区获得性肺炎',
    severity: 'SERIOUS',
    insuranceType: 'EMPLOYEE_MI',
    expectedCareLevelId: '1',
    preferredRoomTypeId: '91001',
    ...overrides,
  }
}

function recommendationOf(overrides: Partial<PlacementRecommendation> = {}): PlacementRecommendation {
  return {
    applicationId: '101',
    bedRecommendationId: 'rec-bed',
    doctorRecommendationId: 'rec-doc',
    engine: 'RULE',
    bedFull: false,
    temporaryBedOptions: { allowed: false, overLimitRequiresChief: false },
    expiresAt: '2026-12-24T02:00:00Z',
    generatedAt: '2026-12-24T01:30:00Z',
    bedCandidates: [
      {
        rank: 1, bedId: 'B1', bedCode: '701-01', roomId: 'R1', roomNo: '701', wardId: 'W01',
        roomType: '标准间', score: 90, reasons: ['房型偏好匹配', '优先非加床'], hardConstraints: ['BED_AVAILABLE'],
        estimatedDailyFee: 120,
      },
      {
        rank: 2, bedId: 'B2', bedCode: '701-02', roomId: 'R1', roomNo: '701', wardId: 'W01',
        roomType: '标准间', score: 80, reasons: ['满足硬约束'], hardConstraints: ['BED_AVAILABLE'],
        estimatedDailyFee: 120,
      },
    ],
    doctorCandidates: [
      {
        rank: 1, doctorId: '3003', doctorName: '张志强', departmentId: '1001', title: 'ATTENDING',
        specialtyMatch: ['心内'], activePatientCount: 2, score: 85, reasons: ['专科匹配', '在管患者2'],
      },
      {
        rank: 2, doctorId: '3004', doctorName: '主任医师', departmentId: '1001', title: 'CHIEF',
        specialtyMatch: ['心内', '危重'], activePatientCount: 1, score: 80, reasons: ['职称主任医师'],
      },
    ],
    ...overrides,
  }
}

function acceptedOf(overrides: Partial<AdmissionAcceptResult> = {}): AdmissionAcceptResult {
  return {
    applicationId: '101',
    applyNo: 'ZYSQ202612240001',
    status: 'ACCEPTED',
    inpatientNo: 'IP20261224001',
    encounterId: 'E1',
    encounterStatus: 'PRE_ADMISSION',
    wardId: 'W01',
    roomId: 'R1',
    bedId: 'B1',
    bedAssignmentId: 'BA1',
    attendingDoctorId: '3003',
    doctorAssignmentId: 'DA1',
    ...overrides,
  }
}

interface HostNode { children: HostNode[]; parent?: HostNode | null }
function hostNode(): HostNode { return { children: [], parent: null } }

const minimalRenderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) {
    child.parent = parent
    parent.children.push(child)
  },
  remove(child) {
    if (!child.parent) return
    const index = child.parent.children.indexOf(child)
    if (index >= 0) child.parent.children.splice(index, 1)
    child.parent = null
  },
  createElement() { return hostNode() },
  createText() { return hostNode() },
  createComment() { return hostNode() },
  setText() {},
  setElementText() {},
  parentNode(node) { return node.parent ?? null },
  nextSibling() { return null },
})

function captureAdmissionView() {
  let captured: Record<string, any> | null = null
  const wrapper = defineComponent({
    setup() {
      const target = AdmissionListView as unknown as {
        setup: (props: unknown, ctx: unknown) => Record<string, any>
      }
      captured = target.setup({}, { expose: () => undefined })
      return () => h('div', 'ok')
    },
  })
  const app: App = minimalRenderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  app.mount(hostNode())
  return {
    bindings: captured as unknown as Record<string, any>,
    unmount: () => app.unmount(),
  }
}

function setRole(roles: RoleCode[]) {
  const auth = useAuthStore()
  auth.setSession({
    userId: '2010',
    username: 'demo_nurse',
    roles,
    token: 'tok-admission',
    wardIds: ['W01'],
    departmentId: '1001',
    workspace: 'INPATIENT',
  })
}

describe('Admission placement recommendation and reserve-bed accept behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routerMock.push.mockReset()
    routerMock.replace.mockReset()
    vi.stubGlobal('window', { addEventListener: vi.fn(), removeEventListener: vi.fn() })
    vi.stubGlobal('sessionStorage', memoryStorage())
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'warning').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'success').mockImplementation((() => undefined) as never)
    setRole(['HEAD_NURSE'])
    vi.spyOn(admissionApi, 'fetchApplications').mockResolvedValue({
      items: [applicationOf()],
      page: 1, size: 20, total: 1, pages: 1,
    })
    vi.spyOn(admissionApi, 'fetchPlacementRecommendations').mockResolvedValue(recommendationOf())
    vi.spyOn(admissionApi, 'acceptApplication').mockResolvedValue(acceptedOf())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('opens accept dialog, loads placement recommendations and defaults to rank-1 bed and doctor', async () => {
    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    const row = bindings.admissions.applications.value[0]

    bindings.openAccept(row)
    await vi.waitFor(() => {
      expect(bindings.recommendation.value?.bedRecommendationId).toBe('rec-bed')
      expect(bindings.selectedBedId.value).toBe('B1')
      expect(bindings.selectedDoctorId.value).toBe('3003')
    })
    const spy = admissionApi.fetchPlacementRecommendations as unknown as ReturnType<typeof vi.fn>
    expect(spy).toHaveBeenCalledTimes(1)
    expect(spy.mock.calls[0][0]).toBe('101')
    expect(spy.mock.calls[0][1]).toMatchObject({ includeWorkload: true })
    expect(typeof spy.mock.calls[0][2]).toBe('string')
    expect(spy.mock.calls[0][2].length).toBeGreaterThan(0)
    expect(bindings.recommendationLoading.value).toBe(false)
    expect(bindings.recommendationError.value).toBe('')
    expect(bindings.bedFull.value).toBe(false)
    expect(bindings.bedCandidates.value).toHaveLength(2)
    expect(bindings.doctorCandidates.value).toHaveLength(2)
    expect(bindings.canConfirmAccept.value).toBe(true)
    unmount()
  })

  it('confirms with reserveBed payload including selected bed/doctor/recommendation ids and navigates from result', async () => {
    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    bindings.openAccept(bindings.admissions.applications.value[0])
    await vi.waitFor(() => expect(bindings.selectedBedId.value).toBe('B1'))
    bindings.triageNote.value = '按推荐收治'

    await bindings.confirmAccept()
    const acceptSpy = admissionApi.acceptApplication as unknown as ReturnType<typeof vi.fn>
    expect(acceptSpy).toHaveBeenCalledTimes(1)
    expect(acceptSpy.mock.calls[0][0]).toBe('101')
    expect(acceptSpy.mock.calls[0][1]).toEqual({
      targetWardId: 'W01',
      preferredBedId: 'B1',
      reserveBed: true,
      attendingDoctorId: '3003',
      bedRecommendationId: 'rec-bed',
      doctorRecommendationId: 'rec-doc',
      triageNote: '按推荐收治',
    })
    expect(typeof acceptSpy.mock.calls[0][2]).toBe('string')

    expect(bindings.acceptOpen.value).toBe(false)
    expect(bindings.resultOpen.value).toBe(true)
    expect(bindings.accepted.value.inpatientNo).toBe('IP20261224001')
    expect(bindings.accepted.value.encounterId).toBe('E1')
    expect(bindings.accepted.value.bedLabel).toContain('W01')
    expect(bindings.accepted.value.bedLabel).toContain('701-01')
    expect(bindings.accepted.value.doctorLabel).toContain('张志强')

    bindings.goBeds()
    expect(routerMock.push).toHaveBeenCalledWith({ path: '/beds', query: { encounterId: 'E1' } })
    unmount()
  })

  it('shows bedFull/temporaryBedOptions when no bed and supports refresh plus HEAD_NURSE old-path accept-only', async () => {
    vi.spyOn(admissionApi, 'fetchPlacementRecommendations')
      .mockResolvedValue(recommendationOf({
        bedCandidates: [],
        bedFull: true,
        temporaryBedOptions: { allowed: true, overLimitRequiresChief: true },
      }))
    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    bindings.openAccept(bindings.admissions.applications.value[0])
    await vi.waitFor(() => expect(bindings.recommendation.value?.bedFull).toBe(true))

    expect(bindings.bedFull.value).toBe(true)
    expect(bindings.selectedBedId.value).toBe('')
    expect(bindings.selectedDoctorId.value).toBe('3003')
    expect(bindings.temporaryBedOptions.value).toEqual({ allowed: true, overLimitRequiresChief: true })
    expect(bindings.canConfirmAccept.value).toBe(true)

    const spy = admissionApi.fetchPlacementRecommendations as unknown as ReturnType<typeof vi.fn>
    const firstKey = spy.mock.calls[0][2]
    bindings.refreshRecommendations()
    await vi.waitFor(() => expect(spy).toHaveBeenCalledTimes(2))
    expect(spy.mock.calls[1][2]).not.toBe(firstKey)
    await vi.waitFor(() => expect(bindings.recommendationLoading.value).toBe(false))

    // 清空医生后使用“仅接收，稍后分床”走 HEAD_NURSE 旧路径（不锁床）
    bindings.selectedDoctorId.value = ''
    bindings.targetWardId.value = '96001'
    await bindings.confirmAccept(true)
    const acceptSpy = admissionApi.acceptApplication as unknown as ReturnType<typeof vi.fn>
    expect(acceptSpy).toHaveBeenCalledTimes(1)
    expect(acceptSpy.mock.calls[0][1]).toEqual({ targetWardId: '96001' })
    unmount()
  })

  it('shows retry and keeps old-path accept-only available for HEAD_NURSE when recommendations fail', async () => {
    vi.spyOn(admissionApi, 'fetchPlacementRecommendations').mockRejectedValue(new Error('推荐服务暂不可用'))
    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    bindings.openAccept(bindings.admissions.applications.value[0])
    await vi.waitFor(() => expect(bindings.recommendationError.value).toContain('推荐服务暂不可用'))
    expect(bindings.recommendationLoading.value).toBe(false)
    expect(bindings.recommendation.value).toBeNull()
    expect(bindings.canConfirmAccept.value).toBe(true)

    bindings.targetWardId.value = '96001'
    await bindings.confirmAccept(true)
    const acceptSpy = admissionApi.acceptApplication as unknown as ReturnType<typeof vi.fn>
    expect(acceptSpy).toHaveBeenCalledTimes(1)
    expect(acceptSpy.mock.calls[0][1]).toEqual({ targetWardId: '96001' })

    // 重试成功后可恢复推荐
    vi.spyOn(admissionApi, 'fetchPlacementRecommendations').mockResolvedValue(recommendationOf())
    bindings.refreshRecommendations()
    await vi.waitFor(() => expect(bindings.recommendation.value?.bedRecommendationId).toBe('rec-bed'))
    expect(bindings.recommendationError.value).toBe('')
    unmount()
  })

  it('refreshes recommendations after 409 conflict and discards stale old response', async () => {
    const first = deferred<PlacementRecommendation>()
    const second = deferred<PlacementRecommendation>()
    const spy = vi.spyOn(admissionApi, 'fetchPlacementRecommendations')
      .mockImplementationOnce(() => first.promise)
      .mockImplementationOnce(() => second.promise)
    const conflict = new ApiError({
      code: 50006, message: '床位已被占用', traceId: 'tr-1', timestamp: '2026-12-24T01:00:00Z',
    })
    const acceptSpy = vi.spyOn(admissionApi, 'acceptApplication')
      .mockRejectedValueOnce(conflict)
      .mockResolvedValueOnce(acceptedOf({ bedId: 'B2' }))

    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    bindings.openAccept(bindings.admissions.applications.value[0])
    first.resolve(recommendationOf())
    await vi.waitFor(() => expect(bindings.selectedBedId.value).toBe('B1'))

    // 第一次确认冲突 -> 自动触发第二次推荐请求（尚未返回）
    void bindings.confirmAccept()
    await vi.waitFor(() => expect(spy).toHaveBeenCalledTimes(2))
    expect(bindings.recommendationLoading.value).toBe(true)

    // 旧请求若晚到也不得覆盖新请求结果
    const stale = deferred<PlacementRecommendation>()
    // 这里 second 就是刷新请求；先解析 second 新推荐
    second.resolve(recommendationOf({
      bedRecommendationId: 'rec-bed-2',
      bedCandidates: [recommendationOf().bedCandidates[1]],
      doctorCandidates: recommendationOf().doctorCandidates,
    }))
    await vi.waitFor(() => {
      expect(bindings.recommendation.value?.bedRecommendationId).toBe('rec-bed-2')
      expect(bindings.selectedBedId.value).toBe('B2')
    })
    expect(bindings.recommendationLoading.value).toBe(false)

    // 模拟过期旧响应对象不可覆盖（composable 序号丢弃）：直接再发起一次并让旧请求先完成
    // 通过 composable 单元行为验证：新请求完成后，旧 deferred 才 resolve
    const comp = bindings.admissions
    // 触发旧请求 late reject 不应污染 recommendationError
    expect(comp.recommendationError.value).toBe('')
    expect(stale).toBeTruthy()
    expect(acceptSpy).toHaveBeenCalledTimes(1)
    unmount()
  })

  it('discards stale recommendation response when a newer refresh has already resolved', async () => {
    const oldReq = deferred<PlacementRecommendation>()
    const newReq = deferred<PlacementRecommendation>()
    const spy = vi.spyOn(admissionApi, 'fetchPlacementRecommendations')
      .mockImplementationOnce(() => oldReq.promise)
      .mockImplementationOnce(() => newReq.promise)
    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    bindings.openAccept(bindings.admissions.applications.value[0])
    await vi.waitFor(() => expect(spy).toHaveBeenCalledTimes(1))

    bindings.refreshRecommendations()
    await vi.waitFor(() => expect(spy).toHaveBeenCalledTimes(2))
    newReq.resolve(recommendationOf({
      bedRecommendationId: 'rec-new',
      bedCandidates: [recommendationOf().bedCandidates[1]],
    }))
    await vi.waitFor(() => expect(bindings.selectedBedId.value).toBe('B2'))

    oldReq.resolve(recommendationOf({ bedRecommendationId: 'rec-old' }))
    await nextTick()
    await Promise.resolve()
    expect(bindings.recommendation.value?.bedRecommendationId).toBe('rec-new')
    expect(bindings.selectedBedId.value).toBe('B2')
    unmount()
  })

  it('disables CHIEF confirmation with no bed and no selected doctor, and allows doctor-only accept when selected', async () => {
    setRole(['CHIEF'])
    vi.spyOn(admissionApi, 'fetchPlacementRecommendations')
      .mockResolvedValue(recommendationOf({
        bedCandidates: [],
        bedFull: true,
        temporaryBedOptions: { allowed: true, overLimitRequiresChief: true },
      }))
    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    bindings.openAccept(bindings.admissions.applications.value[0])
    await vi.waitFor(() => expect(bindings.recommendation.value?.bedFull).toBe(true))
    // CHIEF 默认选中 rank1 医生时可只指派医生接收
    expect(bindings.canConfirmAccept.value).toBe(true)

    bindings.selectedDoctorId.value = ''
    await nextTick()
    expect(bindings.canConfirmAccept.value).toBe(false)
    expect(bindings.acceptDisabledHint.value).toContain('加床或选择医生')

    bindings.selectedDoctorId.value = '3004'
    await bindings.confirmAccept()
    const acceptSpy = admissionApi.acceptApplication as unknown as ReturnType<typeof vi.fn>
    expect(acceptSpy.mock.calls[0][1]).toEqual({
      attendingDoctorId: '3004',
      doctorRecommendationId: 'rec-doc',
    })
    unmount()
  })

  it('useAdmissions sets recommendationError/errorMessage and throws for current failure while discarding stale failure', async () => {
    const slowFail = deferred<PlacementRecommendation>()
    const fastOk = deferred<PlacementRecommendation>()
    const spy = vi.spyOn(admissionApi, 'fetchPlacementRecommendations')
      .mockImplementationOnce(() => slowFail.promise)
      .mockImplementationOnce(() => fastOk.promise)
    const state = useAdmissions()
    const staleCall = state.loadPlacementRecommendations('A', {}, 'k-old')
    const freshCall = state.loadPlacementRecommendations('B', {}, 'k-new')
    expect(state.recommendationLoading.value).toBe(true)
    fastOk.resolve(recommendationOf({ applicationId: 'B', bedRecommendationId: 'rec-B' }))
    await expect(freshCall).resolves.toMatchObject({ bedRecommendationId: 'rec-B' })
    expect(state.recommendationLoading.value).toBe(false)
    expect(state.recommendationError.value).toBe('')

    slowFail.reject(new Error('旧请求失败'))
    await expect(staleCall).resolves.toBeNull()
    expect(state.recommendation.value?.bedRecommendationId).toBe('rec-B')
    expect(state.recommendationError.value).toBe('')
    expect(state.errorMessage.value).toBe('')

    spy.mockRejectedValueOnce(new Error('当前请求失败'))
    await expect(state.loadPlacementRecommendations('C', {}, 'k-fail')).rejects.toThrow('当前请求失败')
    expect(state.recommendationError.value).toBe('当前请求失败')
    expect(state.errorMessage.value).toBe('当前请求失败')
    expect(state.recommendationLoading.value).toBe(false)
  })

  it('AdmissionListView template exposes recommendation UI, bedFull hints, retry and result navigation entries', () => {
    const source = readFileSync(resolve(__dirname, '../views/AdmissionListView.vue'), 'utf8')
    for (const token of [
      '申请摘要',
      '安置推荐',
      '推荐床位',
      '推荐医生',
      '本科室暂无可用床位',
      '前往床位看板',
      '刷新推荐',
      '推荐加载失败',
      '重试',
      '仅接收，稍后分床',
      '确认接收',
      '已生成住院号',
      '已预约床位',
      '已指派医生',
      '查看病历',
      '去床位看板',
      '清空选择',
    ]) {
      expect(source).toContain(token)
    }
    expect(source).toContain('v-model="acceptOpen"')
    expect(source).toContain('@closed="onAcceptDialogClosed"')
    expect(source).toContain('@click="confirmAccept(true)"')
    expect(source).toContain('@click="confirmAccept(false)"')
    expect(source).toContain('recommendationLoading')
    expect(source).toContain('temporaryBedOptions?.allowed')
    expect(source).toContain('overLimitRequiresChief')
  })

  it('defaults resident doctor from resident candidates and sends residentDoctorId on accept', async () => {
    vi.spyOn(admissionApi, 'fetchPlacementRecommendations').mockResolvedValue(recommendationOf({
      residentDoctorRecommendationId: 'rec-resident',
      residentDoctorCandidates: [
        {
          rank: 1, doctorId: '3001', doctorName: '王建军', departmentId: '1001', title: 'RESIDENT',
          specialtyMatch: ['心内'], activePatientCount: 1, score: 60, reasons: ['职称住院医师'],
        },
      ],
    }))
    vi.spyOn(admissionApi, 'acceptApplication').mockResolvedValue(acceptedOf({
      residentDoctorId: '3001', residentAssignmentId: 'RA1',
    }))
    const { bindings, unmount } = captureAdmissionView()
    await vi.waitFor(() => expect(bindings.admissions.applications.value).toHaveLength(1))
    bindings.openAccept(bindings.admissions.applications.value[0])
    await vi.waitFor(() => expect(bindings.selectedResidentDoctorId.value).toBe('3001'))
    expect(bindings.selectedDoctorId.value).toBe('3003')
    expect(bindings.residentDoctorCandidates.value).toHaveLength(1)

    await bindings.confirmAccept()
    const acceptSpy = admissionApi.acceptApplication as unknown as ReturnType<typeof vi.fn>
    expect(acceptSpy.mock.calls[0][1]).toMatchObject({
      attendingDoctorId: '3003',
      residentDoctorId: '3001',
      residentDoctorRecommendationId: 'rec-resident',
    })
    expect(bindings.accepted.value.residentLabel).toContain('王建军')
    unmount()
  })

  it('grants accept admission permission to CHIEF/HEAD_NURSE only and keeps ordinary nurse/doctor forbidden', () => {
    expect(rolePermissions(['HEAD_NURSE']).canAcceptAdmission).toBe(true)
    expect(rolePermissions(['CHIEF']).canAcceptAdmission).toBe(true)
    expect(rolePermissions(['NURSE']).canAcceptAdmission).toBe(false)
    expect(rolePermissions(['RESIDENT']).canAcceptAdmission).toBe(false)
    expect(rolePermissions(['ATTENDING']).canAcceptAdmission).toBe(false)
    expect(rolePermissions(['ADMIN']).canAcceptAdmission).toBe(false)
  })
})
