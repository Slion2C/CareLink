import { afterEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createRenderer, defineComponent, h, nextTick, ssrContextKey } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import type { BedResource } from '../api/config'
import {
  canTransferToTargetBed,
  resolveBedBoardEncounterId,
  resolveBedBoardOperations,
} from '../components/beds/bedBoardOperations'
import BedBoardView from '../views/BedBoardView.vue'
import { useAuthStore } from '../stores/auth'

const routeState = vi.hoisted(() => ({
  query: {} as Record<string, string>,
}))

vi.mock('vue-router', () => ({
  useRoute: () => routeState,
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() }),
}))

interface HostNode {
  tag?: string
  children: HostNode[]
  parent?: HostNode | null
}

function hostNode(tag = ''): HostNode {
  return { tag, children: [], parent: null }
}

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
  createElement(tag) {
    return hostNode(tag)
  },
  createText() {
    return hostNode()
  },
  createComment() {
    return hostNode()
  },
  setText() {},
  setElementText() {},
  parentNode(node) {
    return node.parent ?? null
  },
  nextSibling() {
    return null
  },
})

function captureBedBoardView() {
  let captured: Record<string, any> | null = null
  const wrapper = defineComponent({
    setup() {
      const target = BedBoardView as unknown as {
        setup: (props: unknown, ctx: unknown) => Record<string, any>
      }
      captured = target.setup({}, { expose: () => undefined })
      captured.board.loadWards = vi.fn().mockResolvedValue(undefined)
      captured.board.loadEncounters = vi.fn().mockResolvedValue(undefined)
      return () => h('div', 'ok')
    },
  })
  const app = minimalRenderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  app.mount(hostNode('root'))
  return {
    bindings: captured as unknown as Record<string, any>,
    unmount: () => app.unmount(),
  }
}

function bedOf(overrides: Partial<BedResource> = {}): BedResource {
  return {
    bedId: 'bed-1',
    wardId: 'W01',
    roomId: 'R501',
    roomNo: '501',
    bedCode: '501-01',
    bedType: 'STANDARD',
    status: 'AVAILABLE',
    isAddedBed: false,
    ...overrides,
  }
}

function viewSource(): string {
  return readFileSync(resolve(__dirname, '../views/BedBoardView.vue'), 'utf8')
    .replace(/\r\n/g, '\n')
}

const manager = { canManageBed: true, canRecommendBed: true }
const doctor = { canManageBed: false, canRecommendBed: true }

describe('Bed board operation state machine behavior', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    routeState.query = {}
  })

  it('resolves bed board encounter by query/bed/encounter existence with current/first fallback', () => {
    const beds = [
      bedOf({ bedId: 'bed-1', status: 'OCCUPIED', currentEncounterId: 'E1' }),
      bedOf({ bedId: 'bed-2', status: 'OCCUPIED', currentEncounterId: 'E2' }),
    ]
    const encounters = [{ encounterId: 'E1' }, { encounterId: 'E2' }, { encounterId: 'E3' }]
    expect(resolveBedBoardEncounterId(beds, encounters, 'E2', 'E1')).toBe('E2')
    expect(resolveBedBoardEncounterId(beds, encounters, 'E3', 'E1')).toBe('E3')
    expect(resolveBedBoardEncounterId(beds, encounters, 'invalid', 'E1')).toBe('E1')
    expect(resolveBedBoardEncounterId(beds, encounters, '', 'E2')).toBe('E2')
    expect(resolveBedBoardEncounterId(beds, encounters, '', '')).toBe('E1')
    expect(resolveBedBoardEncounterId(beds, encounters, 'invalid', 'stale')).toBe('E1')
    expect(resolveBedBoardEncounterId([], [{ encounterId: 'E9' }], 'bad', 'stale')).toBe('E9')
    expect(resolveBedBoardEncounterId([], [], 'E1', 'E2')).toBe('')
  })

  it('resolves every bed state with mutually exclusive operations and role flags', () => {
    const none = resolveBedBoardOperations(null, manager)
    expect(none).toMatchObject({
      phase: 'UNSELECTED',
      canOccupy: false,
      canRelease: false,
      canTransfer: false,
      canRecommend: true,
    })
    expect(none.hint).toContain('请先选择床位')
    expect(resolveBedBoardOperations(undefined, doctor).canRecommend).toBe(true)

    const empty = resolveBedBoardOperations(bedOf(), manager)
    expect(empty.phase).toBe('EMPTY')
    expect([empty.canOccupy, empty.canRelease, empty.canTransfer]).toEqual([true, false, false])
    expect(empty.hint).toContain('空闲')
    expect(empty.hint).toContain('占用')

    const emptyDoctor = resolveBedBoardOperations(bedOf(), doctor)
    expect(emptyDoctor.phase).toBe('EMPTY')
    expect([emptyDoctor.canOccupy, emptyDoctor.canRelease, emptyDoctor.canTransfer])
      .toEqual([false, false, false])
    expect(emptyDoctor.canRecommend).toBe(true)

    const occupied = resolveBedBoardOperations(
      bedOf({ status: 'OCCUPIED', currentEncounterId: 'E1' }),
      manager,
    )
    expect(occupied.phase).toBe('OCCUPIED')
    expect([occupied.canOccupy, occupied.canRelease, occupied.canTransfer]).toEqual([false, true, true])
    expect(occupied.hint).toContain('释放')
    expect(occupied.hint).toContain('转床')

    // 非空床即使锁定也允许释放/转床（锁床只拦截空床占用）
    const lockedOccupied = resolveBedBoardOperations(
      bedOf({ status: 'OCCUPIED', currentEncounterId: 'E1', isLocked: true, lockReason: '隔离' }),
      manager,
    )
    expect(lockedOccupied.phase).toBe('OCCUPIED')
    expect([lockedOccupied.canOccupy, lockedOccupied.canRelease, lockedOccupied.canTransfer])
      .toEqual([false, true, true])

    const occupiedNoPatient = resolveBedBoardOperations(
      bedOf({ status: 'OCCUPIED', currentEncounterId: null }),
      manager,
    )
    expect(occupiedNoPatient.canRelease).toBe(true)
    expect(occupiedNoPatient.canTransfer).toBe(false)

    const reserved = resolveBedBoardOperations(
      bedOf({ status: 'RESERVED', currentEncounterId: 'E2' }),
      manager,
    )
    expect(reserved.phase).toBe('RESERVED')
    expect([reserved.canOccupy, reserved.canRelease, reserved.canTransfer]).toEqual([false, true, true])
    expect(reserved.hint).toContain('已预约')

    const reservedDoctor = resolveBedBoardOperations(
      bedOf({ status: 'RESERVED', currentEncounterId: 'E2' }),
      doctor,
    )
    expect([reservedDoctor.canOccupy, reservedDoctor.canRelease, reservedDoctor.canTransfer])
      .toEqual([false, false, false])

    const locked = resolveBedBoardOperations(
      bedOf({ status: 'AVAILABLE', isLocked: true, lockReason: '终末消毒' }),
      manager,
    )
    expect(locked.phase).toBe('LOCKED')
    expect([locked.canOccupy, locked.canRelease, locked.canTransfer]).toEqual([false, false, false])
    expect(locked.hint).toContain('床位已锁定')
    expect(locked.hint).toContain('终末消毒')

    const cleaning = resolveBedBoardOperations(bedOf({ status: 'CLEANING' }), manager)
    expect(cleaning.phase).toBe('CLEANING')
    expect([cleaning.canOccupy, cleaning.canRelease, cleaning.canTransfer]).toEqual([false, false, false])
    expect(cleaning.hint).toContain('清洁')

    const maintenance = resolveBedBoardOperations(bedOf({ status: 'MAINTENANCE' }), manager)
    expect(maintenance.phase).toBe('MAINTENANCE')
    expect([maintenance.canOccupy, maintenance.canRelease, maintenance.canTransfer])
      .toEqual([false, false, false])
    expect(maintenance.hint).toContain('维护')

    const disabled = resolveBedBoardOperations(bedOf({ status: 'DISABLED' }), manager)
    expect(disabled.phase).toBe('UNAVAILABLE')
    expect([disabled.canOccupy, disabled.canRelease, disabled.canTransfer]).toEqual([false, false, false])
    expect(disabled.hint).toContain('停用')

    const unknown = resolveBedBoardOperations(bedOf({ status: 'UNKNOWN_STATE' }), manager)
    expect(unknown.phase).toBe('UNAVAILABLE')
    expect([unknown.canOccupy, unknown.canRelease, unknown.canTransfer]).toEqual([false, false, false])
    expect(unknown.hint).toContain('暂不可操作')

    expect(resolveBedBoardOperations(bedOf(), {
      canManageBed: true,
      canRecommendBed: false,
    }).canRecommend).toBe(false)

    const raw = bedOf({ status: 'OCCUPIED', currentEncounterId: 'E1', isLocked: true })
    const snapshot = JSON.stringify(raw)
    resolveBedBoardOperations(raw, manager)
    expect(JSON.stringify(raw)).toBe(snapshot)
  })

  it('allows transferring only to another available unlocked bed', () => {
    const currentBedId = 'bed-current'
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-target', status: 'AVAILABLE' }), currentBedId)).toBe(true)
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-target', status: 'AVAILABLE' }), '')).toBe(true)
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-target', status: 'AVAILABLE' }), null)).toBe(true)
    expect(canTransferToTargetBed(bedOf({ bedId: currentBedId, status: 'AVAILABLE' }), currentBedId)).toBe(false)
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-target', status: 'AVAILABLE', isLocked: true }), currentBedId))
      .toBe(false)
    expect(canTransferToTargetBed(bedOf({ bedId: '', status: 'AVAILABLE' }), currentBedId)).toBe(false)
    expect(canTransferToTargetBed(null, currentBedId)).toBe(false)
    expect(canTransferToTargetBed(undefined, currentBedId)).toBe(false)

    for (const status of ['OCCUPIED', 'RESERVED', 'CLEANING', 'MAINTENANCE', 'DISABLED', 'UNKNOWN']) {
      expect(canTransferToTargetBed(bedOf({ bedId: `bed-${status}`, status }), currentBedId))
        .toBe(false)
    }
  })

  it('renders the operation panel by state machine and keeps CAD map bindings', () => {
    const view = viewSource()

    for (const token of [
      'resolveBedBoardOperations',
      'bedOperations',
      'bedOperations.canOccupy',
      'bedOperations.canRelease',
      'bedOperations.canTransfer',
      'bedOperations.canRecommend',
      'bedOperations.hint',
      '{{ bedOperations.hint }}',
      'phase-${bedOperations.phase.toLowerCase()}',
      'v-if="!selectedBed || selectedBed.status === \'AVAILABLE\'"',
      '规则推荐空床',
      '确认占床',
      '释放床位',
      '转床',
      '仅空床可转入',
      '当前病区暂无可转入的空床',
      '抢床冲突会提示并刷新当前病区。',
      'CanvasBedMap',
      'pickCadBed',
      '@select-bed="pickCadBed"',
      ':ward-name=',
      ':beds=',
      ':active-filter=',
      ':selected-bed-id=',
      ':ai-recommended-map=',
      ':critical-bed-nos=',
      ':allergy-bed-nos=',
      'canManageBed',
      'canRecommendBed',
      'canApproveOverflowBed',
      '临时加床',
      'recommend(',
      'assignBedToEncounter(',
      'releaseEncounterBed(',
      'transferBed(',
    ]) {
      expect(view).toContain(token)
    }
    expect(view).toMatch(/v-if="bedOperations\.canOccupy"[\s\S]{0,900}@click="assign"/)
    expect(view).toMatch(/v-if="bedOperations\.canRelease"[\s\S]{0,900}@click="release"/)
    expect(view).toMatch(/v-if="bedOperations\.canTransfer"[\s\S]{0,900}@click="transfer"/)
    expect(view).toContain('v-model="targetBedId"')
    expect(view).toContain('v-for="bed in transferTargetOptions"')
    expect(view).toContain('placeholder="目标空床（仅空床可转入）"')
    expect(view).toContain('请选择目标空床')
    expect(view).toMatch(/v-if="targetBedId && !transferTargetOptions\.some[\s\S]{0,240}disabled/)
    expect(view).toContain(':label="\'请选择目标空床\'"')
    expect(view).toContain(':value="targetBedId"')
    expect(view).toContain('当前床位缺少占用患者信息，暂不可释放')
    expect(view).toMatch(/v-if="selectedBed\?\.currentEncounterId"[\s\S]{0,300}@click="release"/)
    expect(view).toMatch(/watch\(\(\) => board\.beds\.value[\s\S]{0,700}selectedBed\.value = fresh/)
    expect(view).toContain('phase-empty')
    expect(view).toContain('phase-occupied')
    expect(view).toContain('phase-cleaning')
  })

  it('guards handlers, validates transfer target twice and syncs selected bed/encounter on reload and pick', () => {
    const view = viewSource()

    const assignStart = view.indexOf('async function assign()')
    const releaseStart = view.indexOf('async function release()')
    const transferStart = view.indexOf('async function transfer()')
    const tempStart = view.indexOf('async function createTemp()')
    expect(assignStart).toBeGreaterThanOrEqual(0)
    expect(releaseStart).toBeGreaterThan(assignStart)
    expect(transferStart).toBeGreaterThan(releaseStart)
    expect(tempStart).toBeGreaterThan(transferStart)

    const assignBlock = view.slice(assignStart, releaseStart)
    expect(assignBlock.indexOf('请先选择待分床患者')).toBeLessThan(assignBlock.indexOf('请先选择床位'))
    expect(assignBlock).toContain('if (!bedOperations.value.canOccupy)')
    expect(assignBlock).toContain('ElMessage.warning(bedOperations.value.hint)')
    expect(assignBlock.indexOf('canOccupy')).toBeLessThan(assignBlock.indexOf('assignBedToEncounter('))

    const releaseBlock = view.slice(releaseStart, transferStart)
    const canReleaseAt = releaseBlock.indexOf('if (!bedOperations.value.canRelease)')
    const bedEncounterAt = releaseBlock.indexOf("const bedEncounterId = selectedBed.value?.currentEncounterId ?? ''")
    const patientGuardAt = releaseBlock.indexOf('if (!bedEncounterId || selectedEncounterId.value !== bedEncounterId)')
    const patientWarningAt = releaseBlock.indexOf("ElMessage.warning('当前床位缺少有效的占用患者信息，请重新选择床位')")
    const releaseReasonAt = releaseBlock.indexOf("requireText(releaseReason.value, '释放原因')")
    const releaseCallAt = releaseBlock.indexOf('board.releaseEncounterBed(bedEncounterId')
    expect(releaseBlock).not.toContain('请先选择患者')
    expect(canReleaseAt).toBeGreaterThanOrEqual(0)
    expect(bedEncounterAt).toBeGreaterThan(canReleaseAt)
    expect(patientGuardAt).toBeGreaterThan(bedEncounterAt)
    expect(patientWarningAt).toBeGreaterThan(patientGuardAt)
    expect(releaseReasonAt).toBeGreaterThan(patientWarningAt)
    expect(releaseCallAt).toBeGreaterThan(releaseReasonAt)
    expect(releaseBlock).toContain('ElMessage.warning(bedOperations.value.hint)')
    expect(releaseBlock).toContain('encounterId: bedEncounterId')
    expect(releaseBlock).not.toContain('board.releaseEncounterBed(selectedEncounterId.value')

    const transferBlock = view.slice(transferStart, tempStart)
    expect(transferBlock.indexOf('请先选择患者'))
      .toBeLessThan(transferBlock.indexOf('if (!bedOperations.value.canTransfer)'))
    expect(transferBlock).toContain('ElMessage.warning(bedOperations.value.hint)')
    expect(transferBlock).toContain('const targetBed = board.beds.value.find((bed) => bed.bedId === targetBedId.value) ?? null')
    expect(transferBlock).toContain('if (!canTransferToTargetBed(targetBed, selectedBed.value?.bedId))')
    expect(transferBlock).toContain("ElMessage.warning('请选择空床作为转床目标')")
    expect(transferBlock.indexOf('canTransferToTargetBed(targetBed'))
      .toBeLessThan(transferBlock.indexOf("requireText(transferReason.value, '转床原因')"))
    expect(transferBlock).not.toContain("requireText(targetBedId.value")
    expect(transferBlock).toContain('targetBedId: targetBedId.value')
    expect(transferBlock).toContain('transferBed(')

    const watchStart = view.indexOf('watch(() => board.beds.value')
    const watchEnd = view.indexOf('onMounted(async () => {', watchStart)
    expect(watchStart).toBeGreaterThanOrEqual(0)
    expect(watchEnd).toBeGreaterThan(watchStart)
    const watchBlock = view.slice(watchStart, watchEnd)
    expect(watchBlock).toContain('const current = selectedBed.value')
    expect(watchBlock).toContain('const fresh = beds.find((bed) => bed.bedId === current.bedId) ?? null')
    expect(watchBlock).toContain('selectedBed.value = fresh')
    expect(watchBlock).toContain('if (fresh?.currentEncounterId)')
    expect(watchBlock).toContain('selectedEncounterId.value = fresh.currentEncounterId')
    expect(watchBlock).toContain("else if (fresh && fresh.status !== 'AVAILABLE')")
    expect(watchBlock).toContain("selectedEncounterId.value = ''")
    expect(watchBlock).toContain('if (!fresh)')
    expect(watchBlock).toContain("targetBedId.value = ''")

    const pickStart = view.indexOf('function pickBed(')
    const pickEnd = view.indexOf('function requireText', pickStart)
    expect(pickStart).toBeGreaterThanOrEqual(0)
    expect(pickEnd).toBeGreaterThan(pickStart)
    const pickBlock = view.slice(pickStart, pickEnd)
    expect(pickBlock).toContain('selectedBed.value = bed')
    expect(pickBlock).toContain('targetBedId.value = bed.bedId')
    expect(pickBlock).toContain('if (bed.currentEncounterId)')
    expect(pickBlock).toContain('selectedEncounterId.value = bed.currentEncounterId')
    expect(pickBlock).toContain("else if (bed.status !== 'AVAILABLE')")
    expect(pickBlock).toContain("selectedEncounterId.value = ''")

    const mountStart = view.indexOf('onMounted(async () => {')
    const mountEnd = view.indexOf('async function changeWard', mountStart)
    const mountBlock = view.slice(mountStart, mountEnd)
    expect(mountBlock).toContain('await board.loadWards()')
    expect(mountBlock).toContain('await board.selectWard(')
    expect(mountBlock).toContain('await board.loadEncounters()')
    expect(mountBlock).toContain('pickBed(matched)')
  })

  it('runtime bindings clear stale patient for non-empty beds without encounter and reject mismatched release', async () => {
    setActivePinia(createPinia())
    const auth = useAuthStore()
    auth.setSession({
      userId: '90004',
      username: 'demo_head_nurse',
      roles: ['HEAD_NURSE'],
      token: 'tok-bed',
      wardIds: ['W01'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    const warningSpy = vi.spyOn(ElMessage, 'warning').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'success').mockImplementation((() => undefined) as never)
    const mounted = captureBedBoardView()
    const bindings = mounted.bindings
    await vi.waitFor(() => expect(bindings.board.loadEncounters).toHaveBeenCalled())
    await nextTick()

    const occupiedWithPatient = bedOf({
      bedId: 'bed-occupied',
      bedCode: '501-01',
      status: 'OCCUPIED',
      currentEncounterId: 'E1',
    })
    const occupiedWithoutPatient = bedOf({
      bedId: 'bed-occupied-no-patient',
      bedCode: '501-02',
      status: 'OCCUPIED',
      currentEncounterId: null,
    })
    const emptyBed = bedOf({ bedId: 'bed-empty', bedCode: '501-03', status: 'AVAILABLE' })
    bindings.board.beds.value = [occupiedWithPatient, occupiedWithoutPatient, emptyBed]

    // 非空床有患者 -> 同步；非空床无患者 -> 清空旧患者；空床无患者 -> 保留待分床患者
    bindings.selectedEncounterId.value = 'E-stale'
    bindings.pickBed(occupiedWithPatient)
    expect(bindings.selectedBed.value?.bedId).toBe('bed-occupied')
    expect(bindings.targetBedId.value).toBe('bed-occupied')
    expect(bindings.selectedEncounterId.value).toBe('E1')

    bindings.pickBed(occupiedWithoutPatient)
    expect(bindings.selectedBed.value?.bedId).toBe('bed-occupied-no-patient')
    expect(bindings.selectedEncounterId.value).toBe('')

    bindings.selectedEncounterId.value = 'E-pending'
    bindings.pickBed(emptyBed)
    expect(bindings.selectedEncounterId.value).toBe('E-pending')

    // watch 刷新时：非空床丢失 currentEncounterId -> 同步清空 selectedEncounterId
    bindings.pickBed(occupiedWithPatient)
    expect(bindings.selectedEncounterId.value).toBe('E1')
    bindings.board.beds.value = [
      bedOf({ bedId: 'bed-occupied', bedCode: '501-01', status: 'OCCUPIED', currentEncounterId: null }),
      emptyBed,
    ]
    await nextTick()
    expect(bindings.selectedBed.value?.currentEncounterId).toBeNull()
    expect(bindings.selectedEncounterId.value).toBe('')

    // 旧患者 ID 与床 currentEncounterId 不一致时：不得调用释放 API
    const releaseSpy = vi.spyOn(bindings.board, 'releaseEncounterBed').mockResolvedValue(undefined)
    bindings.selectedEncounterId.value = 'E-stale'
    await bindings.release()
    expect(releaseSpy).not.toHaveBeenCalled()
    expect(warningSpy).toHaveBeenCalledWith('当前床位缺少有效的占用患者信息，请重新选择床位')

    // 正常情况下用床位的 currentEncounterId 释放
    bindings.board.beds.value = [occupiedWithPatient, emptyBed]
    bindings.pickBed(occupiedWithPatient)
    bindings.releaseReason.value = '患者离床'
    releaseSpy.mockClear()
    warningSpy.mockClear()
    await bindings.release()
    expect(releaseSpy).toHaveBeenCalledWith('E1', '患者离床', 'bed-occupied', expect.any(String))
    expect(warningSpy).not.toHaveBeenCalled()
    mounted.unmount()
  })
})
