import { describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { Encounter } from '../api/encounters'
import {
  createOrderCreateCoordinator,
  filterOrderPatientCards,
  resolveOrderEncounterId,
} from '../components/orders/orderPatientCards'

function deferred<T = void>() {
  let resolveRaw: (value: T | PromiseLike<T>) => void = () => undefined
  let rejectRaw: (reason?: unknown) => void = () => undefined
  const promise = new Promise<T>((done, fail) => {
    resolveRaw = done
    rejectRaw = fail
  })
  return {
    promise,
    resolve: (value?: T | PromiseLike<T>) => resolveRaw(value as T),
    reject: (reason?: unknown) => rejectRaw(reason),
  }
}

function encounterOf(overrides: Partial<Encounter> = {}): Encounter {
  return {
    encounterId: 'enc-1',
    inpatientNo: 'IP20261220001',
    applicationId: 'app-1',
    patientId: '10001',
    status: 'IN_HOSPITAL',
    admittingDepartmentId: '1001',
    wardId: 'W01',
    roomId: 'R01',
    bedId: 'bed-501-01',
    attendingDoctorId: '3001',
    residentDoctorId: '3002',
    primaryNurseId: '4010',
    careLevelId: null,
    insuranceType: null,
    severity: null,
    admissionType: 'ELECTIVE',
    admissionDiagnosisCode: null,
    admissionDiagnosisName: '急性支气管炎',
    admissionTime: '2026-12-20T02:00:00Z',
    expectedDischargeDate: null,
    dischargeTime: null,
    replacedByEncounterId: null,
    reissueReason: null,
    version: 0,
    createdAt: '2026-12-20T02:00:00Z',
    sourceRegistrationId: null,
    ...overrides,
  }
}

describe('Order patient cards behavior', () => {
  it('filters patient cards by inpatientNo, patientId, diagnosis, ward, bed, attending/resident doctor keywords safely', () => {
    const encounters = [
      encounterOf(),
      encounterOf({
        encounterId: 'enc-2',
        inpatientNo: 'IP20261220002',
        patientId: '10002',
        wardId: 'W02',
        bedId: 'bed-502-03',
        admissionDiagnosisName: '冠心病',
        attendingDoctorId: '3004',
        residentDoctorId: '3005',
      }),
      encounterOf({
        encounterId: 'enc-3',
        inpatientNo: 'IP20261220003',
        patientId: '10005',
        wardId: null,
        bedId: null,
        admissionDiagnosisName: null,
        attendingDoctorId: '3006',
        residentDoctorId: null,
      }),
    ]
    const snapshot = JSON.stringify(encounters)

    expect(filterOrderPatientCards(encounters, { keyword: '' })).toHaveLength(3)
    expect(filterOrderPatientCards(encounters, { keyword: '   ' })).toHaveLength(3)
    expect(filterOrderPatientCards(encounters, { keyword: 'ip20261220002' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '10005' }).map((e) => e.encounterId))
      .toEqual(['enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '冠心病' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: 'w02' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '502-03' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '3004' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '3005' }).map((e) => e.encounterId))
      .toEqual(['enc-2'])
    expect(filterOrderPatientCards(encounters, { keyword: '3006' }).map((e) => e.encounterId))
      .toEqual(['enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '无匹配' })).toEqual([])
    // 空字段安全处理，不因 null 崩坏
    expect(filterOrderPatientCards(encounters, { keyword: 'null' })).toEqual([])
    // 不修改原数组/对象
    expect(encounters).toHaveLength(3)
    expect(JSON.stringify(encounters)).toBe(snapshot)
  })

  it('resolves order page encounter by query, falls back to current/first and validates invalid preset', () => {
    const encounters = [encounterOf({ encounterId: 'enc-1' }), encounterOf({ encounterId: 'enc-2' })]
    // 同页 AI navigate query 变化：命中 query 指定患者
    expect(resolveOrderEncounterId(encounters, 'enc-2', 'enc-1')).toBe('enc-2')
    // query 无效（无权限/失效）时保留当前有效患者，不切到空患者/白屏
    expect(resolveOrderEncounterId(encounters, 'enc-not-accessible', 'enc-1')).toBe('enc-1')
    // query 被清空时保留当前有效患者；当前为空时回退首个患者
    expect(resolveOrderEncounterId(encounters, '', 'enc-2')).toBe('enc-2')
    expect(resolveOrderEncounterId(encounters, '', '')).toBe('enc-1')
    // 初始 onMounted：有效 preset 选中对应患者；无效 preset 经存在性校验后回退首个，而非保留无效 ID
    expect(resolveOrderEncounterId(encounters, 'enc-2')).toBe('enc-2')
    expect(resolveOrderEncounterId(encounters, 'enc-invalid')).toBe('enc-1')
    expect(resolveOrderEncounterId([], 'enc-1', 'enc-2')).toBe('')
  })

  it('OrderManagementView watches route.query.encounterId for same-page patient switching and validates preset', () => {
    const view = readFileSync(resolve(__dirname, '../views/OrderManagementView.vue'), 'utf8')
    expect(view).toContain('resolveOrderEncounterId')
    expect(view).toContain('resolveOrderEncounterId(orders.encounters.value, preset)')
    expect(view).toMatch(/watch\(\(\) => route\.query\.encounterId/)
    expect(view).toContain('resolveOrderEncounterId(orders.encounters.value, preferred, orders.selectedEncounterId.value)')
    expect(view).toContain('await changeEncounter(target)')
  })

  it('combines ward filter with keyword, treats blank ward as no filter and keeps original order', () => {
    const encounters = [
      encounterOf(),
      encounterOf({ encounterId: 'enc-2', wardId: 'W02', admissionDiagnosisName: '冠心病' }),
      encounterOf({ encounterId: 'enc-3', wardId: 'W01', admissionDiagnosisName: '2型糖尿病' }),
      encounterOf({ encounterId: 'enc-4', wardId: null, admissionDiagnosisName: '待查' }),
    ]

    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: 'W01' }).map((e) => e.encounterId))
      .toEqual(['enc-1', 'enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: ' w01 ' }).map((e) => e.encounterId))
      .toEqual(['enc-1', 'enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '糖尿病', wardId: 'W01' }).map((e) => e.encounterId))
      .toEqual(['enc-3'])
    expect(filterOrderPatientCards(encounters, { keyword: '糖尿病', wardId: 'W02' })).toEqual([])
    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: '   ' })).toHaveLength(4)
    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: '' })).toHaveLength(4)
    expect(filterOrderPatientCards(encounters, { keyword: '', wardId: 'W99' })).toEqual([])
  })

  it('renders filterable patient cards with per-card order action and patient-bound dialog title', () => {
    const view = readFileSync(resolve(__dirname, '../views/OrderManagementView.vue'), 'utf8')
    expect(view).toContain('filterOrderPatientCards')
    expect(view).toContain('filteredPatientEncounters')
    expect(view).toContain('patientKeyword')
    expect(view).toContain('wardFilter')
    expect(view).toContain('wardOptions')
    expect(view).toContain('患者卡片')
    expect(view).toContain('位患者')
    expect(view).toContain('v-for="encounter in filteredPatientEncounters"')
    expect(view).toContain('patient-card-grid')
    expect(view).toContain('patient-card-item')
    expect(view).toContain(':class="{ \'is-selected\': encounter.encounterId === orders.selectedEncounterId.value }"')
    expect(view).toContain('@click="changeEncounter(encounter.encounterId)"')
    expect(view).toContain('@click.stop="openCreateFor(encounter)"')
    expect(view).toContain('openCreateFor(encounter)')
    expect(view).toContain('async function openCreateFor(encounter: Encounter)')
    expect(view).toContain('orders.selectedEncounterId.value = encounter.encounterId')
    expect(view).toContain('orders.previewPlans.value = []')
    expect(view).toContain('resetCreateForm()')
    expect(view).toContain('开立医嘱 ·')
    expect(view).toContain('createDialogTitle')
    expect(view).toContain(':title="createDialogTitle"')
    expect(view).toContain('placeholder="筛选患者：住院号 / 患者编号 / 诊断 / 病区 / 床位 / 医生"')
    expect(view).toContain('v-model.trim="patientKeyword"')
    expect(view).toContain('v-model="wardFilter"')
    expect(view).toContain('暂无在院患者')
    expect(view).toContain('没有匹配的患者卡片')
    expect(view).toContain('v-loading="orders.loading.value"')
    // 移除顶部全局患者下拉与全局开立按钮
    expect(view).not.toContain('placeholder="选择在院患者"')
    expect(view).not.toContain('@click="createOpen = true"')
    // 保留既有医嘱筛选与开立/预览能力
    expect(view).toContain('statusFilter')
    expect(view).toContain('typeFilter')
    expect(view).toContain('拆分预览')
    expect(view).toContain('正式开立并提交')
    expect(view).toContain('createFormal')
    expect(view).toContain('resetCreateForm')
    expect(view).toContain('route.query.encounterId')
    // 并发防护与预设患者入口
    expect(view).toContain('createOrderCreateCoordinator')
    expect(view).toContain('openingEncounterId')
    expect(view).toContain('createOpenCoordinator.invalidatePending()')
    expect(view).toContain('presetPatientTitle')
    expect(view).not.toContain('当前指定住院 {{ orders.selectedEncounterId.value }}')
    expect(view).toContain('openCreateForSelected')
    expect(view).toContain('@click.stop="openCreateForSelected"')
    expect(view).toContain(':disabled="openingEncounterId === encounter.encounterId"')
    expect(view).toContain('createOpenCoordinator')
    expect(view).toContain('orderType: \'LONG\'')
    expect(view).toContain('routeCode: \'IVGTT\'')
    expect(view).toContain('frequencyCode: \'BID\'')
    expect(view).toContain('itemSuggestionsClosed.value = true')
    expect(view).toContain('highlightedSuggestionIndex.value = 0')
  })

  it('rejects duplicate open clicks and resolves open-create only for the latest current request', async () => {
    let selectedEncounterId = ''
    let openingEncounterId: string | null = null
    let resetCount = 0
    let previewClearCount = 0
    let dialogOpenCount = 0
    const errors: string[] = []
    const gates = [deferred(), deferred(), deferred()]
    let loadCount = 0
    const coordinator = createOrderCreateCoordinator({
      getSelectedEncounterId: () => selectedEncounterId,
      setSelectedEncounterId: (id) => { selectedEncounterId = id },
      getOpeningEncounterId: () => openingEncounterId,
      setOpeningEncounterId: (id) => { openingEncounterId = id },
      loadOrders: () => {
        const gate = gates[loadCount]
        loadCount += 1
        return gate.promise
      },
      getErrorMessage: () => '加载失败',
      onError: (message) => { errors.push(message) },
      resetCreateForm: () => { resetCount += 1 },
      clearPreviewPlans: () => { previewClearCount += 1 },
      openCreateDialog: () => { dialogOpenCount += 1 },
    })

    // 同一患者快速双击：第二次直接拒绝，不重复 loadOrders/reset
    const first = coordinator.openCreateFor('enc-1')
    expect(loadCount).toBe(1)
    expect(openingEncounterId).toBe('enc-1')
    await expect(coordinator.openCreateFor('enc-1')).resolves.toBe(false)
    expect(loadCount).toBe(1)
    gates[0].resolve()
    await expect(first).resolves.toBe(true)
    expect(selectedEncounterId).toBe('enc-1')
    expect(resetCount).toBe(1)
    expect(previewClearCount).toBe(1)
    expect(dialogOpenCount).toBe(1)
    expect(openingEncounterId).toBeNull()

    // A→B 快速切换：A 的迟到响应不得重置表单/打开弹窗/覆盖当前患者
    const requestA = coordinator.openCreateFor('enc-A')
    const requestB = coordinator.openCreateFor('enc-B')
    expect(selectedEncounterId).toBe('enc-B')
    expect(openingEncounterId).toBe('enc-B')
    expect(loadCount).toBe(3)
    gates[1].resolve()
    await expect(requestA).resolves.toBe(false)
    expect(selectedEncounterId).toBe('enc-B')
    expect(resetCount).toBe(1)
    expect(previewClearCount).toBe(1)
    expect(dialogOpenCount).toBe(1)
    expect(openingEncounterId).toBe('enc-B')
    gates[2].resolve()
    await expect(requestB).resolves.toBe(true)
    expect(selectedEncounterId).toBe('enc-B')
    expect(resetCount).toBe(2)
    expect(previewClearCount).toBe(2)
    expect(dialogOpenCount).toBe(2)
    expect(openingEncounterId).toBeNull()
    expect(errors).toEqual([])
  })

  it('ignores stale failures, reports current failure only and resets old form when reopening', async () => {
    let selectedEncounterId = ''
    let openingEncounterId: string | null = null
    let resetCount = 0
    let dialogOpenCount = 0
    let formDraft = '旧草稿'
    const errors: string[] = []
    const gates = [deferred(), deferred()]
    let loadCount = 0
    const coordinator = createOrderCreateCoordinator({
      getSelectedEncounterId: () => selectedEncounterId,
      setSelectedEncounterId: (id) => { selectedEncounterId = id },
      getOpeningEncounterId: () => openingEncounterId,
      setOpeningEncounterId: (id) => { openingEncounterId = id },
      loadOrders: () => {
        const gate = gates[loadCount]
        loadCount += 1
        return gate.promise
      },
      getErrorMessage: () => '医嘱列表加载失败',
      onError: (message) => { errors.push(message) },
      resetCreateForm: () => {
        resetCount += 1
        formDraft = ''
      },
      clearPreviewPlans: () => undefined,
      openCreateDialog: () => { dialogOpenCount += 1 },
    })

    // A→B 切换后 A 失败：不提示、不重置、不打开弹窗
    const requestA = coordinator.openCreateFor('enc-A')
    const requestB = coordinator.openCreateFor('enc-B')
    gates[0].reject(new Error('A failed'))
    await expect(requestA).resolves.toBe(false)
    expect(errors).toEqual([])
    expect(resetCount).toBe(0)
    expect(dialogOpenCount).toBe(0)

    // 当前 B 失败：仅当前上下文提示，并完成本次打开（保留既有失败后仍可打开行为）
    gates[1].reject(new Error('B failed'))
    await expect(requestB).resolves.toBe(true)
    expect(errors).toEqual(['医嘱列表加载失败'])
    expect(resetCount).toBe(1)
    expect(formDraft).toBe('')
    expect(dialogOpenCount).toBe(1)
    expect(openingEncounterId).toBeNull()

    // 再次打开新患者：重置上次已填写内容
    formDraft = '阿司匹林肠溶片'
    const nextGate = deferred()
    loadCount = 0
    const coordinator2 = createOrderCreateCoordinator({
      getSelectedEncounterId: () => selectedEncounterId,
      setSelectedEncounterId: (id) => { selectedEncounterId = id },
      getOpeningEncounterId: () => openingEncounterId,
      setOpeningEncounterId: (id) => { openingEncounterId = id },
      loadOrders: () => nextGate.promise,
      getErrorMessage: () => '医嘱列表加载失败',
      onError: (message) => { errors.push(message) },
      resetCreateForm: () => {
        resetCount += 1
        formDraft = ''
      },
      clearPreviewPlans: () => undefined,
      openCreateDialog: () => { dialogOpenCount += 1 },
    })
    const reopen = coordinator2.openCreateFor('enc-C')
    nextGate.resolve()
    await expect(reopen).resolves.toBe(true)
    expect(selectedEncounterId).toBe('enc-C')
    expect(resetCount).toBe(2)
    expect(formDraft).toBe('')
  })

  it('invalidates pending open request when manually switching patient', async () => {
    let selectedEncounterId = ''
    let openingEncounterId: string | null = null
    let resetCount = 0
    let dialogOpenCount = 0
    const gate = deferred()
    const coordinator = createOrderCreateCoordinator({
      getSelectedEncounterId: () => selectedEncounterId,
      setSelectedEncounterId: (id) => { selectedEncounterId = id },
      getOpeningEncounterId: () => openingEncounterId,
      setOpeningEncounterId: (id) => { openingEncounterId = id },
      loadOrders: () => gate.promise,
      getErrorMessage: () => '加载失败',
      onError: () => undefined,
      resetCreateForm: () => { resetCount += 1 },
      clearPreviewPlans: () => undefined,
      openCreateDialog: () => { dialogOpenCount += 1 },
    })

    const pending = coordinator.openCreateFor('enc-A')
    expect(openingEncounterId).toBe('enc-A')
    // 模拟 changeEncounter 手动切换：递增序号并清空 opening 状态
    coordinator.invalidatePending()
    selectedEncounterId = 'enc-B'
    expect(openingEncounterId).toBeNull()
    gate.resolve()
    await expect(pending).resolves.toBe(false)
    expect(selectedEncounterId).toBe('enc-B')
    expect(resetCount).toBe(0)
    expect(dialogOpenCount).toBe(0)
  })
})
