import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createPinia, setActivePinia } from 'pinia'
import {
  createRenderer,
  createSSRApp,
  defineComponent,
  h,
  nextTick,
  reactive,
  ssrContextKey,
  type App,
} from 'vue'
import { renderToString } from 'vue/server-renderer'
import type {
  AllergyCreateRequest,
  AllergyItemView,
  AllergyProfileView,
  AllergyReviewRequest,
} from '../api/allergy'
import * as allergyApi from '../api/allergy'
import type { EmrPatientBox, EmrRecord, EmrTimelineItem, PatientEmrTimeline } from '../api/emr'
import * as emrApi from '../api/emr'
import {
  buildEmrBookPages,
  nextRecordSeqFor,
  type EmrBookPage,
} from '../components/emr/emrPatientTimeline'
import EmrRecordBook from '../components/emr/EmrRecordBook.vue'
import EmrWorkbenchView from '../views/EmrWorkbenchView.vue'
import { rolePermissions } from '../composables/useRolePermissions'
import { useAuthStore } from '../stores/auth'
import { labelOf } from '../utils/labels'

const routeState = vi.hoisted(() => ({
  query: {} as Record<string, string | string[] | null>,
  path: '/emr',
}))
const routerMock = vi.hoisted(() => ({
  replace: vi.fn().mockResolvedValue(undefined),
  push: vi.fn().mockResolvedValue(undefined),
}))

vi.mock('vue-router', () => ({
  useRoute: () => routeState,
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

function boxOf(overrides: Partial<EmrPatientBox> = {}): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张建国',
    encounterId: 'enc-1',
    inpatientNo: 'IP-20261223-1001',
    wardId: 'W01',
    bedId: '501-01',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-21T02:00:00Z',
    status: 'IN_HOSPITAL',
    allergyStatus: 'NONE_KNOWN',
    recordCount: 2,
    latestRecordDate: '2026-12-23',
    latestRecordTitle: '日常病程记录（入院第2天）',
    latestRecordStatus: 'DRAFT',
    latestRecordEmrCategory: 'INPATIENT',
    ...overrides,
  }
}

function recordOf(overrides: Partial<EmrRecord> = {}): EmrRecord {
  return {
    recordId: 'r-1',
    recordNo: 'EMR-20261223-1201',
    emrCategory: 'INPATIENT',
    encounterId: 'enc-1',
    registrationId: null,
    patientId: '10001',
    recordType: 'DAILY_COURSE',
    title: '日常病程记录（入院第2天）',
    recordDate: '2026-12-23',
    recordSeq: 2,
    templateId: '1',
    templateVersion: '1.0',
    authorDoctorId: '3001',
    departmentId: '1001',
    status: 'DRAFT',
    reviewStage: 'RESIDENT_DRAFT',
    dueRule: null,
    dueAt: null,
    qcStatus: null,
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: 'v-1',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 0,
    createdAt: '2026-12-23T01:00:00Z',
    ...overrides,
  }
}

function itemOf(record: EmrRecord, sections = [
  { code: 'chiefComplaint', title: '病情变化', content: '咳嗽较前减轻' },
]): EmrTimelineItem {
  return { record, latestVersionNo: 1, sections }
}

function allergyItemOf(overrides: Partial<AllergyItemView> = {}): AllergyItemView {
  return {
    allergyId: 'a-1',
    allergyType: 'DRUG',
    allergenName: '青霉素',
    reaction: '皮疹',
    severity: 'SEVERE',
    sourceType: 'STAFF_RECORDED',
    status: 'PENDING',
    recordedBy: '3001',
    reviewedBy: null,
    reviewedAt: null,
    createdAt: '2026-12-23T00:00:00Z',
    updatedAt: '2026-12-23T00:00:00Z',
    ...overrides,
  }
}

function allergyOf(
  status: string,
  version = 1,
  items: AllergyItemView[] = [],
): AllergyProfileView {
  return {
    patientId: '10001',
    allergyStatus: status,
    version,
    reviewedBy: status === 'UNKNOWN' ? null : '3001',
    reviewedAt: status === 'UNKNOWN' ? null : '2026-12-23T00:00:00Z',
    updatedAt: '2026-12-23T00:00:00Z',
    items,
  }
}

function timelineOf(items: EmrTimelineItem[]): PatientEmrTimeline {
  return { patientId: '10001', patientName: '张建国', items }
}

/* --------------------------- 最小渲染器（仅挂载包装组件，无 DOM） --------------------------- */

interface HostNode {
  children: HostNode[]
  parent?: HostNode | null
}

function hostNode(): HostNode {
  return { children: [], parent: null }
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
  createElement: () => hostNode(),
  createText: () => hostNode(),
  createComment: () => hostNode(),
  setText() {},
  setElementText() {},
  parentNode: (node) => node.parent ?? null,
  nextSibling: (node) => {
    const siblings = node.parent?.children ?? []
    const index = siblings.indexOf(node)
    return index >= 0 ? (siblings[index + 1] ?? null) : null
  },
})

/* --------------------------- SSR 渲染（验证模板/样式/属性） --------------------------- */

function registerSsrStubs(app: App) {
  app.component('ElButton', defineComponent({
    name: 'ElButton',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('button', { ...attrs, type: 'button' }, slots.default?.())
    },
  }))
  app.component('ElAlert', defineComponent({
    name: 'ElAlert',
    inheritAttrs: false,
    setup(_, { attrs }) {
      return () => h('div', {
        class: attrs.class,
        'data-alert': attrs.type ?? '',
      }, typeof attrs.title === 'string' ? attrs.title : '')
    },
  }))
  app.component('ElTag', defineComponent({
    name: 'ElTag',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('span', { 'data-tag': String(attrs.type ?? '') }, slots.default?.())
    },
  }))
  app.component('ElInput', defineComponent({
    name: 'ElInput',
    inheritAttrs: false,
    setup(_, { attrs }) {
      return () => h('input', {
        ...attrs,
        value: typeof attrs.modelValue === 'string' ? attrs.modelValue : '',
      })
    },
  }))
  app.component('ElSelect', defineComponent({
    name: 'ElSelect',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('select', { ...attrs }, slots.default?.())
    },
  }))
  app.component('ElOption', defineComponent({
    name: 'ElOption',
    inheritAttrs: false,
    setup(_, { attrs }) {
      return () => h('option', { value: attrs.value }, typeof attrs.label === 'string' ? attrs.label : '')
    },
  }))
}

interface BookProps {
  patient: EmrPatientBox
  pages: EmrBookPage[]
  pageIndex: number
  allergyProfile: AllergyProfileView | null
  allergyLoading: boolean
  allergyError: string
  canOpenRecord: (item: EmrTimelineItem) => boolean
  readonlyHint?: (item: EmrTimelineItem) => string
  focusRecordId?: string | null
  highlightPendingSign?: boolean
  canCreateAllergy?: boolean
  canConfirmAllergy?: boolean
  canReviewAllergy?: boolean
  allergySubmitting?: boolean
}

function defaultBookProps(overrides: Partial<BookProps> = {}): BookProps {
  const patient = overrides.patient ?? boxOf()
  return {
    patient,
    pages: buildEmrBookPages(patient, [
      itemOf(recordOf({ recordId: 'r-1', title: '入院记录' })),
      itemOf(recordOf({ recordId: 'r-2', title: '首次病程记录', status: 'PENDING_SIGN' })),
      itemOf(recordOf({ recordId: 'r-3', title: '日常病程记录', status: 'SIGNED' })),
    ]),
    pageIndex: 0,
    allergyProfile: allergyOf('UNKNOWN'),
    allergyLoading: false,
    allergyError: '',
    canOpenRecord: () => true,
    highlightPendingSign: false,
    canReviewAllergy: false,
    allergySubmitting: false,
    focusRecordId: null,
    ...overrides,
  }
}

async function renderBookHtml(overrides: Partial<BookProps> = {}): Promise<string> {
  const props = defaultBookProps(overrides)
  const app = createSSRApp(defineComponent({
    setup() {
      return () => h(EmrRecordBook, props)
    },
  }))
  app.config.warnHandler = () => undefined
  registerSsrStubs(app)
  return renderToString(app)
}

function tocButtonsHtml(html: string): string[] {
  const nav = html.match(/<nav[^>]*aria-label="病历目录"[^>]*>([\s\S]*?)<\/nav>/)?.[1] ?? ''
  return [...nav.matchAll(/<button[\s\S]*?<\/button>/g)].map((match) => match[0])
}

function expectTabAlert(tabHtml: string, danger: boolean, badge: string) {
  expect(tabHtml).toContain('emr-book__toc-item')
  if (danger) {
    expect(tabHtml).toMatch(/class="[^"]*\bis-danger\b/)
    expect(tabHtml).toContain('emr-book__toc-alert')
    expect(tabHtml).toContain(`data-alert="${badge}"`)
    expect(tabHtml).toContain(badge)
  } else {
    expect(tabHtml).not.toMatch(/class="[^"]*\bis-danger\b/)
    expect(tabHtml).not.toContain('emr-book__toc-alert')
    expect(tabHtml).not.toContain('退回待改')
    expect(tabHtml).not.toContain('待审签')
    expect(tabHtml).not.toContain('未核实')
    expect(tabHtml).not.toContain('未获取')
  }
}

/**
 * 捕获 EmrRecordBook setup 绑定（Vite SSR 变换下组件无客户端 render，
 * 使用捕获绑定 + 响应式 props 验证 watcher / computed / emit 行为）。
 */
function captureBook(initial: Partial<BookProps> = {}) {
  const props = reactive<BookProps>(defaultBookProps(initial))
  const emitted: Array<{ event: string; args: unknown[] }> = []
  const pageUpdates: number[] = []
  let bindings: Record<string, any> = {}
  const wrapper = defineComponent({
    setup() {
      const target = EmrRecordBook as unknown as {
        setup: (p: unknown, ctx: unknown) => Record<string, any>
      }
      bindings = target.setup(props, {
        expose: () => undefined,
        emit: (event: string, ...args: unknown[]) => {
          emitted.push({ event, args })
          if (event === 'update:pageIndex' && typeof args[0] === 'number') {
            pageUpdates.push(args[0])
            props.pageIndex = args[0]
          }
        },
      })
      return () => h('div')
    },
  })
  const app = minimalRenderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  app.mount(hostNode())
  return {
    props,
    bindings,
    emitted,
    pageUpdates,
    unmount: () => app.unmount(),
  }
}

async function settle() {
  await nextTick()
  await nextTick()
}

describe('EMR 病历书危急项标红 + 过敏史内联核实 + AI 精准定位行为', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routeState.query = {}
    routeState.path = '/emr'
    routerMock.replace.mockReset().mockResolvedValue(undefined)
    routerMock.push.mockReset().mockResolvedValue(undefined)
    vi.stubGlobal('sessionStorage', memoryStorage())
  })

  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('第 1 页过敏史 UNKNOWN / 获取失败时目录页签标红，核实为 NONE_KNOWN 或 HAS_ALLERGY 后自动消除', async () => {
    // 初始 UNKNOWN：红色边框 + 浅红底 + 未核实徽章
    const unknownHtml = await renderBookHtml({
      allergyProfile: allergyOf('UNKNOWN'),
      patient: boxOf({ allergyStatus: 'UNKNOWN' }),
    })
    const unknownTabs = tocButtonsHtml(unknownHtml)
    expect(unknownTabs).toHaveLength(4)
    expectTabAlert(unknownTabs[0], true, '未核实')
    expect(unknownTabs[0]).toContain('1. 患者档案与过敏史')
    expect(unknownTabs[0]).toContain('aria-current="page"')
    expect(unknownTabs[0]).toContain('aria-pressed="true"')
    expect(unknownTabs[1]).toContain('aria-pressed="false"')
    expectTabAlert(unknownTabs[1], false, '')

    // 核实为 NONE_KNOWN：红标自动消除
    const noneHtml = await renderBookHtml({
      allergyProfile: allergyOf('NONE_KNOWN'),
      patient: boxOf({ allergyStatus: 'NONE_KNOWN' }),
    })
    expectTabAlert(tocButtonsHtml(noneHtml)[0], false, '')
    expect(noneHtml).not.toContain('未核实')
    // 第 1 页正文仍正常展示已核实状态
    expect(noneHtml).toContain('未记录已知过敏')

    // 登记过敏史变为 HAS_ALLERGY：红标自动消除
    const hasHtml = await renderBookHtml({
      allergyProfile: allergyOf('HAS_ALLERGY', 2, [
        allergyItemOf({ allergyId: 'a-confirmed', status: 'CONFIRMED' }),
      ]),
      patient: boxOf({ allergyStatus: 'HAS_ALLERGY' }),
    })
    expectTabAlert(tocButtonsHtml(hasHtml)[0], false, '')
    expect(hasHtml).toContain('有过敏史')
    expect(hasHtml).toContain('青霉素')

    // 过敏史接口失败：标红提示未获取
    const errorHtml = await renderBookHtml({
      allergyProfile: null,
      allergyError: '过敏史服务暂不可用',
      patient: boxOf({ allergyStatus: 'UNKNOWN' }),
    })
    expectTabAlert(tocButtonsHtml(errorHtml)[0], true, '未获取')
    expect(errorHtml).toContain('过敏史服务暂不可用')
    expect(errorHtml).toContain('重试')
  })

  it('RETURNED_QC 病历页签标红，状态变为 DRAFT / PENDING_SIGN / SIGNED 后红标自动消除', async () => {
    const patient = boxOf()
    const htmlOfStatus = (status: string, highlightPendingSign = false) => renderBookHtml({
      patient,
      pages: buildEmrBookPages(patient, [
        itemOf(recordOf({ recordId: 'r-qc', title: '手术记录', status })),
      ]),
      allergyProfile: allergyOf('NONE_KNOWN'),
      highlightPendingSign,
    })

    const returnedHtml = await htmlOfStatus('RETURNED_QC')
    const returnedTabs = tocButtonsHtml(returnedHtml)
    expectTabAlert(returnedTabs[1], true, '退回待改')
    expect(returnedTabs[1]).toContain('退回待改')
    expectTabAlert(returnedTabs[0], false, '')

    for (const status of ['DRAFT', 'PENDING_SIGN', 'SIGNED']) {
      const clearedHtml = await htmlOfStatus(status)
      const tabs = tocButtonsHtml(clearedHtml)
      expectTabAlert(tabs[1], false, '')
      expect(clearedHtml).not.toContain('退回待改')
    }
  })

  it('退回样本 status=DRAFT + reviewStage=RETURNED_QC 标红「退回待改」并在病历正文顶部展示质控退回原因，改完消除', async () => {
    const patient = boxOf()
    const reason = '诊断依据不充分，请补充心电图与心肌酶结果'
    const returnedRecord = recordOf({
      recordId: 'r-round',
      title: '查房记录（质控退回样本）',
      recordType: 'WARD_ROUND',
      status: 'DRAFT',
      reviewStage: 'RETURNED_QC',
      qcRevisionNotice: true,
      qcReturnReason: reason,
      qcStatus: 'OVERDUE',
    })
    const html = await renderBookHtml({
      patient,
      pages: buildEmrBookPages(patient, [itemOf(returnedRecord)]),
      pageIndex: 1,
      allergyProfile: allergyOf('NONE_KNOWN'),
      highlightPendingSign: true,
    })

    // status=DRAFT + reviewStage=RETURNED_QC 仍标红「退回待改」，且优先级高于已超时/待审签
    const tabs = tocButtonsHtml(html)
    expectTabAlert(tabs[1], true, '退回待改')
    expect(tabs[1]).toContain('退回待改')
    // 病历正文顶部 el-alert(type=error) 醒目展示退回原因
    expect(html).toContain('emr-book__qc-return-alert')
    expect(html).toContain('data-alert="error"')
    expect(html).toContain(`质控退回原因：${reason}`)
    // WARD_ROUND 文书类型不再显示「未知状态」
    expect(labelOf('WARD_ROUND')).toBe('查房记录')
    expect(html).toContain('文书类型 查房记录')
    expect(html).not.toContain('未知状态')

    // 修改重新提交后 reviewStage 恢复正常：红标与退回原因自动消除
    const revisedHtml = await renderBookHtml({
      patient,
      pages: buildEmrBookPages(patient, [itemOf(recordOf({
        recordId: 'r-round',
        title: '查房记录（质控退回样本）',
        recordType: 'WARD_ROUND',
        status: 'DRAFT',
        reviewStage: 'RESIDENT_DRAFT',
        qcRevisionNotice: false,
        qcReturnReason: null,
        qcStatus: null,
      }))]),
      pageIndex: 1,
      allergyProfile: allergyOf('NONE_KNOWN'),
    })
    expectTabAlert(tocButtonsHtml(revisedHtml)[1], false, '')
    expect(revisedHtml).not.toContain('退回待改')
    expect(revisedHtml).not.toContain('质控退回原因：')

    // 退回但原因为空：页签仍标红，但正文不渲染空的退回原因 alert
    const noReasonHtml = await renderBookHtml({
      patient,
      pages: buildEmrBookPages(patient, [itemOf(recordOf({
        recordId: 'r-round',
        title: '查房记录（质控退回样本）',
        status: 'RETURNED_QC',
        qcReturnReason: '   ',
      }))]),
      pageIndex: 1,
      allergyProfile: allergyOf('NONE_KNOWN'),
    })
    expectTabAlert(tocButtonsHtml(noReasonHtml)[1], true, '退回待改')
    expect(noReasonHtml).not.toContain('质控退回原因：')

    // 非退回记录即使带残留原因文本也不展示退回原因 alert
    const notReturnedHtml = await renderBookHtml({
      patient,
      pages: buildEmrBookPages(patient, [itemOf(recordOf({
        recordId: 'r-round',
        title: '查房记录（质控退回样本）',
        status: 'DRAFT',
        reviewStage: 'RESIDENT_DRAFT',
        qcReturnReason: '历史残留原因',
      }))]),
      pageIndex: 1,
      allergyProfile: allergyOf('NONE_KNOWN'),
    })
    expectTabAlert(tocButtonsHtml(notReturnedHtml)[1], false, '')
    expect(notReturnedHtml).not.toContain('质控退回原因：')
    expect(notReturnedHtml).not.toContain('历史残留原因')
  })

  it('status=DRAFT + qcStatus=OVERDUE 标红「已超时」，优先级与 SIGNED/ARCHIVED 自动消除', async () => {
    const patient = boxOf()
    const renderOverdue = (
      recordOverrides: Partial<EmrRecord>,
      highlightPendingSign = false,
    ) => renderBookHtml({
      patient,
      pages: buildEmrBookPages(patient, [itemOf(recordOf({
        recordId: 'r-over',
        title: '日常病程记录（超时缺陷样本）',
        status: 'DRAFT',
        qcStatus: 'OVERDUE',
        ...recordOverrides,
      }))]),
      pageIndex: 1,
      allergyProfile: allergyOf('NONE_KNOWN'),
      highlightPendingSign,
    })

    // 后端超时样本：status=DRAFT + qcStatus=OVERDUE → 标红「已超时」（不展示退回原因 alert）
    const overdueHtml = await renderOverdue({})
    const overdueTab = tocButtonsHtml(overdueHtml)[1]
    expectTabAlert(overdueTab, true, '已超时')
    expect(overdueTab).toContain('已超时')
    expect(overdueHtml).not.toContain('emr-book__qc-return-alert')
    expect(overdueHtml).not.toContain('质控退回原因：')

    // 未超时（ON_TIME）不标红
    const onTimeHtml = await renderOverdue({ qcStatus: 'ON_TIME' })
    expectTabAlert(tocButtonsHtml(onTimeHtml)[1], false, '')

    // 优先级：退回待改 > 已超时 > 待审签
    const returnedAndOverdueHtml = await renderOverdue({
      status: 'DRAFT',
      reviewStage: 'RETURNED_QC',
      qcStatus: 'OVERDUE',
    }, true)
    expectTabAlert(tocButtonsHtml(returnedAndOverdueHtml)[1], true, '退回待改')

    const pendingAndOverdueHtml = await renderOverdue({
      status: 'PENDING_SIGN',
      qcStatus: 'OVERDUE',
    }, true)
    const pendingAndOverdueTab = tocButtonsHtml(pendingAndOverdueHtml)[1]
    expectTabAlert(pendingAndOverdueTab, true, '已超时')
    expect(pendingAndOverdueTab).not.toContain('待审签')

    // 无审签权限的 DRAFT + OVERDUE 仍标红已超时
    const doctorOnlyPendingHtml = await renderOverdue({ status: 'DRAFT', qcStatus: 'OVERDUE' }, false)
    expectTabAlert(tocButtonsHtml(doctorOnlyPendingHtml)[1], true, '已超时')

    // 已签名 / 已归档后超时缺陷红标自动消除
    for (const status of ['SIGNED', 'ARCHIVED']) {
      const finalizedHtml = await renderOverdue({ status, qcStatus: 'OVERDUE' }, true)
      expectTabAlert(tocButtonsHtml(finalizedHtml)[1], false, '')
      expect(finalizedHtml).not.toContain('已超时')
    }

    // 选中态红色预警：.is-danger.active 规则排在普通 .active 之后且背景为 --danger（不被绿色覆盖）
    const bookSource = readFileSync(resolve(__dirname, '../components/emr/EmrRecordBook.vue'), 'utf8')
    const normalActiveIndex = bookSource.indexOf('.emr-book__toc-item.active {')
    const dangerActiveIndex = bookSource.indexOf('.emr-book__toc-item.is-danger.active {')
    expect(normalActiveIndex).toBeGreaterThanOrEqual(0)
    expect(dangerActiveIndex).toBeGreaterThan(normalActiveIndex)
    const dangerActiveBlock = bookSource.slice(dangerActiveIndex, bookSource.indexOf('}', dangerActiveIndex) + 1)
    expect(dangerActiveBlock).toContain('background: var(--danger)')
    expect(bookSource).toContain('isReturnedQcRecord(record)')
    expect(bookSource).toContain("record.reviewStage === 'RETURNED_QC'")
    expect(bookSource).toContain("record.qcStatus === 'OVERDUE'")
    expect(bookSource).toContain('class="emr-book__qc-return-alert"')
    expect(bookSource).toContain('type="error"')
    expect(bookSource).toContain(':title="`质控退回原因：${currentQcReturnReason}`"')

    // 选中被标红的明细页时，目录按钮同时含 is-danger 与 active（红标选中态）
    const selectedOverdueTab = tocButtonsHtml(overdueHtml)[1]
    expect(selectedOverdueTab).toContain('active')
    expect(selectedOverdueTab).toContain('is-danger')
    const returnedSelected = await renderOverdue({ reviewStage: 'RETURNED_QC' }, false)
    const dangerSelectedTab = tocButtonsHtml(returnedSelected)[1]
    expect(dangerSelectedTab).toContain('is-danger')
    expect(dangerSelectedTab).toContain('active')
  })

  it('PENDING_SIGN 仅在 highlightPendingSign=true 时显示待审签预警，签审完成后自动消除', async () => {
    const patient = boxOf()
    const pages = (status: string) => buildEmrBookPages(patient, [
      itemOf(recordOf({ recordId: 'r-sign', title: '首次病程记录', status })),
    ])

    // 无审签权限（如责任护士/住院医师）：不显示待审签红标与徽章
    const noPermissionHtml = await renderBookHtml({
      patient,
      pages: pages('PENDING_SIGN'),
      allergyProfile: allergyOf('NONE_KNOWN'),
      highlightPendingSign: false,
    })
    expectTabAlert(tocButtonsHtml(noPermissionHtml)[1], false, '')
    expect(noPermissionHtml).not.toContain('待审签')

    // 有审签权限（主治/主任）：显示醒目待审签徽章
    const permissionHtml = await renderBookHtml({
      patient,
      pages: pages('PENDING_SIGN'),
      allergyProfile: allergyOf('NONE_KNOWN'),
      highlightPendingSign: true,
    })
    expectTabAlert(tocButtonsHtml(permissionHtml)[1], true, '待审签')
    expect(tocButtonsHtml(permissionHtml)[1]).toContain('待审签')

    // 签审完成变为 SIGNED：待审签预警自动消除
    const signedHtml = await renderBookHtml({
      patient,
      pages: pages('SIGNED'),
      allergyProfile: allergyOf('NONE_KNOWN'),
      highlightPendingSign: true,
    })
    expectTabAlert(tocButtonsHtml(signedHtml)[1], false, '')
    expect(signedHtml).not.toContain('待审签')
  })

  it('focusRecordId 自动翻页定位对应病历页（含异步 items 加载命中、手动翻页不拉回、新 focus 到达再定位）', async () => {
    const patient = boxOf()
    const items = [
      itemOf(recordOf({ recordId: 'r-1', title: '入院记录', createdAt: '2026-12-23T03:00:00Z' })),
      itemOf(recordOf({ recordId: 'r-2', title: '首次病程记录', createdAt: '2026-12-23T02:00:00Z' })),
      itemOf(recordOf({ recordId: 'r-3', title: '日常病程记录', createdAt: '2026-12-23T01:00:00Z' })),
    ]
    const book = captureBook({
      patient,
      pages: buildEmrBookPages(patient, []),
      focusRecordId: 'r-2',
      allergyProfile: allergyOf('NONE_KNOWN'),
    })
    expect(book.props.pageIndex).toBe(0)

    // 异步时间轴加载完成：自动命中 r-2 并翻到对应页（profile=0, r-1=1, r-2=2, r-3=3）
    book.props.pages = buildEmrBookPages(patient, items)
    await settle()
    expect(book.props.pageIndex).toBe(2)
    expect(book.bindings.currentPage.value?.item?.record.recordId).toBe('r-2')
    expect(book.bindings.currentIndex.value).toBe(2)
    expect(book.pageUpdates).toEqual([2])

    // 用户手动翻回第 1 页
    book.bindings.goTo(0)
    await settle()
    expect(book.props.pageIndex).toBe(0)
    const updatesAfterManual = book.pageUpdates.length

    // 普通刷新（pages 引用变化）后不强行拉回用户手动翻页
    book.props.pages = buildEmrBookPages(patient, [...items])
    await settle()
    expect(book.props.pageIndex).toBe(0)
    expect(book.pageUpdates.length).toBe(updatesAfterManual)

    // 新的 focusRecordId 到达：重新定位到 r-3
    book.props.focusRecordId = 'r-3'
    await settle()
    expect(book.props.pageIndex).toBe(3)
    expect(book.bindings.currentPage.value?.item?.record.recordId).toBe('r-3')

    // 清空后同一 focusRecordId 再次到达（AI 再次点击入口）：可再次定位
    book.props.focusRecordId = null
    await settle()
    book.bindings.goTo(0)
    await settle()
    expect(book.props.pageIndex).toBe(0)
    book.props.focusRecordId = 'r-2'
    await settle()
    expect(book.props.pageIndex).toBe(2)
    book.unmount()

    // 挂载时 pages 已就绪：onMounted 首次命中即定位
    const preloaded = captureBook({
      patient,
      pages: buildEmrBookPages(patient, items),
      focusRecordId: 'r-3',
      allergyProfile: allergyOf('NONE_KNOWN'),
    })
    await settle()
    expect(preloaded.props.pageIndex).toBe(3)
    expect(preloaded.bindings.currentPage.value?.item?.record.recordId).toBe('r-3')
    preloaded.unmount()
  })

  it('canReviewAllergy 门控：医生可见核实/登记入口，只读角色不可见；内联核实/登记事件触发', async () => {
    const unknownWithPending = allergyOf('UNKNOWN', 2, [
      allergyItemOf({ allergyId: 'a-pending', status: 'PENDING' }),
    ])

    // 只读角色（QC_OFFICER / ADMIN）：不显示任何操作按钮，但仍保留目录红标预警
    const readonlyHtml = await renderBookHtml({
      allergyProfile: unknownWithPending,
      canReviewAllergy: false,
    })
    expect(readonlyHtml).not.toContain('确认无已知过敏')
    expect(readonlyHtml).not.toContain('登记过敏史')
    expect(readonlyHtml).not.toContain('确认该过敏条目')
    expectTabAlert(tocButtonsHtml(readonlyHtml)[0], true, '未核实')

    // 有权限且无待核条目（UNKNOWN）：显示确认无已知过敏 + 登记入口（兼容兜底 canReviewAllergy=true）
    const doctorHtml = await renderBookHtml({
      allergyProfile: allergyOf('UNKNOWN', 2, []),
      canReviewAllergy: true,
    })
    expect(doctorHtml).toContain('确认无已知过敏')
    expect(doctorHtml).toContain('登记过敏史')
    expect(doctorHtml).not.toContain('确认该过敏条目')
    expect(doctorHtml).not.toContain('提交过敏史')

    // 模板事件接线
    const bookSource = readFileSync(resolve(__dirname, '../components/emr/EmrRecordBook.vue'), 'utf8')
    expect(bookSource).toContain('@click="emit(\'confirm-none-known\')"')
    expect(bookSource).toContain('@click="emit(\'confirm-allergy-item\', pending.allergyId)"')
    expect(bookSource).toContain('@click="toggleAllergyForm"')
    expect(bookSource).toContain('@click="submitAllergyForm"')
    expect(bookSource).toContain('@click="closeAllergyForm"')

    // 事件触发：过敏表单状态 / 默认值 / 必填校验 / 提交负载
    const book = captureBook({
      allergyProfile: allergyOf('UNKNOWN', 2, []),
      canReviewAllergy: true,
    })
    expect(book.bindings.allergyFormOpen.value).toBe(false)
    expect({ ...book.bindings.allergyForm }).toEqual({
      allergenName: '',
      allergyType: 'DRUG',
      severity: 'MODERATE',
      reaction: '',
    })

    book.bindings.toggleAllergyForm()
    expect(book.bindings.allergyFormOpen.value).toBe(true)

    // 必填校验：未填过敏原名称不触发 create-allergy
    book.bindings.submitAllergyForm()
    expect(book.emitted.some((entry) => entry.event === 'create-allergy')).toBe(false)
    expect(book.bindings.allergyFormError.value).toBe('请填写过敏原名称')

    // 填写后提交：默认类型 DRUG、严重程度 MODERATE，去除首尾空白
    book.bindings.allergyForm.allergenName = ' 青霉素 '
    book.bindings.allergyForm.reaction = ' 皮疹 '
    book.bindings.submitAllergyForm()
    expect(book.emitted).toContainEqual({
      event: 'create-allergy',
      args: [{ allergenName: '青霉素', allergyType: 'DRUG', severity: 'MODERATE', reaction: '皮疹' }],
    })

    // 收起/关闭表单并清空校验错误
    book.bindings.closeAllergyForm()
    expect(book.bindings.allergyFormOpen.value).toBe(false)
    expect(book.bindings.allergyFormError.value).toBe('')

    // 提交中禁用按钮，避免重复提交
    const submittingHtml = await renderBookHtml({
      allergyProfile: allergyOf('UNKNOWN', 2, []),
      canReviewAllergy: true,
      allergySubmitting: true,
    })
    expect(submittingHtml).toMatch(/<button[^>]*disabled[^>]*>[\s\S]*?确认无已知过敏/)
    book.unmount()
  })

  it('UNKNOWN 且存在 PENDING 过敏条目时隐藏「确认无已知过敏」，仅展示「确认该过敏条目」避免 409', async () => {
    const pendingProfile = allergyOf('UNKNOWN', 2, [
      allergyItemOf({ allergyId: 'a-pending-1', allergenName: '青霉素', status: 'PENDING' }),
      allergyItemOf({ allergyId: 'a-pending-2', allergenName: '头孢曲松', status: 'PENDING' }),
    ])

    // 医生（可复核）：存在待核条目时不显示「确认无已知过敏」，避免 ALG-03 NONE_KNOWN 409
    const doctorWithPending = await renderBookHtml({
      allergyProfile: pendingProfile,
      canCreateAllergy: true,
      canConfirmAllergy: true,
    })
    expect(doctorWithPending).not.toContain('确认无已知过敏')
    expect(doctorWithPending).toContain('确认该过敏条目')
    expect(doctorWithPending.match(/确认该过敏条目/g)?.length).toBe(2)
    expect(doctorWithPending).toContain('登记过敏史')
    expect(doctorWithPending).not.toContain('提交过敏史')
    // 目录仍提示未核实
    expectTabAlert(tocButtonsHtml(doctorWithPending)[0], true, '未核实')

    // 无 PENDING 条目且 UNKNOWN：「确认无已知过敏」正常展示
    const noPending = await renderBookHtml({
      allergyProfile: allergyOf('UNKNOWN', 2, []),
      canCreateAllergy: true,
      canConfirmAllergy: true,
    })
    expect(noPending).toContain('确认无已知过敏')
    expect(noPending).not.toContain('确认该过敏条目')

    // 有 PENDING 条目但非复核角色（护士）：两个复核按钮均不可见，仅保留登记入口
    const nurseWithPending = await renderBookHtml({
      allergyProfile: pendingProfile,
      canCreateAllergy: true,
      canConfirmAllergy: false,
      canReviewAllergy: true,
    })
    expect(nurseWithPending).toContain('登记过敏史')
    expect(nurseWithPending).not.toContain('确认无已知过敏')
    expect(nurseWithPending).not.toContain('确认该过敏条目')

    // 不一致数据保护：UNKNOWN 但存在 CONFIRMED 条目时，后端 NONE_KNOWN 同样会 409，隐藏按钮
    const inconsistent = allergyOf('UNKNOWN', 2, [
      allergyItemOf({ allergyId: 'a-confirmed', status: 'CONFIRMED' }),
    ])
    const confirmedHtml = await renderBookHtml({
      allergyProfile: inconsistent,
      canCreateAllergy: true,
      canConfirmAllergy: true,
    })
    expect(confirmedHtml).not.toContain('确认无已知过敏')
  })

  it('权限拆分口径：canReviewAllergy 保留为 ALG-02 登记门控（医生+护理），ALG-03 复核由显式 canConfirmAllergy 仅医生控制', () => {
    for (const role of ['RESIDENT', 'ATTENDING', 'CHIEF', 'DOCTOR', 'NURSE', 'HEAD_NURSE'] as const) {
      // canReviewAllergy 维持既有契约（登记 = 医生+护士/护士长），未被破坏
      expect(rolePermissions([role]).canReviewAllergy).toBe(true)
    }
    expect(rolePermissions(['QC_OFFICER']).canReviewAllergy).toBe(false)
    expect(rolePermissions(['ADMIN']).canReviewAllergy).toBe(false)
  })

  it('组件零直连 API：EmrRecordBook 仅通过 props/emits 协作，EmrWorkbenchView 复用 useAllergy 并完成控件接线', () => {
    const book = readFileSync(resolve(__dirname, '../components/emr/EmrRecordBook.vue'), 'utf8')
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')

    // 书本组件不含任何 API 调用/导入（仅允许既有纯类型导入）
    expect(book).not.toContain('useAllergy')
    expect(book).not.toContain('allergyApi')
    expect(book).not.toContain('reviewAllergy(')
    expect(book).not.toContain('createAllergy(')
    expect(book).not.toContain('fetch(')
    expect(book.includes("from '@/api") || book.includes('from "@/api')).toBe(false)

    // 目录红标 / 待签 / 聚焦 / 过敏内联操作契约
    expect(book).toContain('is-danger')
    expect(book).toContain('未核实')
    expect(book).toContain('退回待改')
    expect(book).toContain('待审签')
    expect(book).toContain('aria-current')
    expect(book).toContain('aria-pressed')
    expect(book).toContain('focusRecordId')
    expect(book).toContain('highlightPendingSign')
    expect(book).toContain('canCreateAllergy')
    expect(book).toContain('canConfirmAllergy')
    expect(book).toContain('canReviewAllergy')
    expect(book).toContain('showConfirmNoneKnown')
    expect(book).toContain('pendingAllergyItems.value.length === 0')
    expect(book).toContain('确认无已知过敏')
    expect(book).toContain('登记过敏史')
    expect(book).toContain('确认该过敏条目')
    expect(book).toContain('prefers-reduced-motion: reduce')
    expect(book).toContain('var(--danger)')

    // 视图复用 useAllergy、传权限/聚焦 props、响应内联事件并刷新时间轴与患者列表
    expect(view).toContain('useAllergy()')
    expect(view).toContain('allergyStation.reviewAllergy(')
    expect(view).toContain('allergyStation.createAllergy(')
    expect(view).toContain("const { canEditEmr, canUseAiAssistant } = useRolePermissions()")
    expect(view).toContain('const { canSignInpatientEmr, canReviewAllergy } = useRolePermissions()')
    expect(view).toContain(':focus-record-id="focusedRecordId"')
    expect(view).toContain(':highlight-pending-sign="canSignInpatientEmr"')
    expect(view).toContain(':can-create-allergy="canCreateAllergy"')
    expect(view).toContain(':can-confirm-allergy="canConfirmAllergy"')
    expect(view).toContain(':can-review-allergy="canReviewAllergy"')
    expect(view).toContain('const canCreateAllergy = computed(() => canReviewAllergy.value)')
    expect(view).toContain('const canConfirmAllergy = computed(')
    expect(view).toContain("role === 'DOCTOR' || role === 'RESIDENT' || role === 'ATTENDING' || role === 'CHIEF'")
    expect(view).toContain('if (!canConfirmAllergy.value || allergyStation.submitting.value)')
    expect(view).toContain('if (!canCreateAllergy.value || allergyStation.submitting.value)')
    expect(view).toContain('@confirm-none-known="confirmNoneKnownAllergy"')
    expect(view).toContain('@create-allergy="createAllergyInline"')
    expect(view).toContain('@confirm-allergy-item="confirmAllergyItem"')
    expect(view).toContain('routeRecordId')
    expect(view).toContain("const ALLERGY_PURPOSE = 'INPATIENT_RECORD'")
    expect(view).toContain("const ALLERGY_REVIEW_CONFIRM_NONE_KNOWN = 'NONE_KNOWN'")
    expect(view).toContain("const ALLERGY_REVIEW_CONFIRM_ITEM = 'CONFIRMED'")
    expect(view).toContain('timelineStation.refreshSelected()')
    expect(view).toContain('timelineStation.loadPatients()')
    expect(view).toContain('await timelineStation.refreshSelected()')
    expect(view).toContain('await timelineStation.loadPatients()')
    expect(view).toContain('nextRecordSeqFor(recordScope, timelineStation.timeline.value, editor.store.records)')
    expect(view).toContain('recordSeq,')
  })

  it('nextRecordSeqFor：同日同类型自动递增（无记录=1、已有1→2、已有1和3→4、不同日期/类型/就诊互不影响）', () => {
    const scope = {
      encounterId: 'enc-1',
      registrationId: '',
      recordType: 'DAILY_COURSE',
      recordDate: '2026-12-23',
    }
    // 无匹配记录返回 1
    expect(nextRecordSeqFor(scope, [], [])).toBe(1)
    expect(nextRecordSeqFor(scope)).toBe(1)
    expect(nextRecordSeqFor(scope, null, undefined)).toBe(1)

    // 不同日期 / 不同文书类型 / 不同 encounterId 互不影响
    expect(nextRecordSeqFor(scope, [
      recordOf({ recordId: 'other-date', recordSeq: 7, recordDate: '2026-12-22' }),
      recordOf({ recordId: 'other-type', recordSeq: 9, recordType: 'ADMISSION', recordDate: '2026-12-23' }),
      recordOf({ recordId: 'other-enc', recordSeq: 5, encounterId: 'enc-2', recordDate: '2026-12-23' }),
    ], [])).toBe(1)

    // 已有 recordSeq=1 → 返回 2
    expect(nextRecordSeqFor(scope, [itemOf(recordOf({
      recordId: 'r-day-1',
      recordSeq: 1,
      recordType: 'DAILY_COURSE',
      recordDate: '2026-12-23',
    }))], [])).toBe(2)

    // timeline 与 editor.records 两来源合并扫描：已有 1 和 3 → 返回 4（忽略其他类型/日期）
    expect(nextRecordSeqFor(
      scope,
      [itemOf(recordOf({
        recordId: 'r-day-1',
        recordSeq: 1,
        recordType: 'DAILY_COURSE',
        recordDate: '2026-12-23',
      }))],
      [
        recordOf({
          recordId: 'r-day-3',
          recordSeq: 3,
          recordType: 'DAILY_COURSE',
          recordDate: '2026-12-23',
        }),
        recordOf({ recordId: 'r-adm', recordSeq: 6, recordType: 'ADMISSION', recordDate: '2026-12-23' }),
        recordOf({ recordId: 'r-yday', recordSeq: 8, recordType: 'DAILY_COURSE', recordDate: '2026-12-22' }),
      ],
    )).toBe(4)

    // 缺省 / 非正 recordSeq 视为 1：只有缺省记录 → 2；与 2 共存 → 3
    expect(nextRecordSeqFor(scope, [
      { encounterId: 'enc-1', recordType: 'DAILY_COURSE', recordDate: '2026-12-23' },
    ])).toBe(2)
    expect(nextRecordSeqFor(scope, [
      { recordSeq: 2, encounterId: 'enc-1', recordType: 'DAILY_COURSE', recordDate: '2026-12-23' },
      { recordSeq: 0, encounterId: 'enc-1', recordType: 'DAILY_COURSE', recordDate: '2026-12-23' },
      { recordSeq: -3, encounterId: 'enc-1', recordType: 'DAILY_COURSE', recordDate: '2026-12-23' },
    ])).toBe(3)

    // 门诊场景按 registrationId + recordType + recordDate 计算
    const outpatientScope = {
      encounterId: '',
      registrationId: 'reg-1',
      recordType: 'OUTPATIENT_INITIAL',
      recordDate: '2026-12-23',
    }
    expect(nextRecordSeqFor(outpatientScope, [
      recordOf({
        recordId: 'op-1',
        encounterId: null,
        registrationId: 'reg-1',
        recordSeq: 2,
        recordType: 'OUTPATIENT_INITIAL',
        recordDate: '2026-12-23',
      }),
      recordOf({
        recordId: 'op-other-reg',
        encounterId: null,
        registrationId: 'reg-2',
        recordSeq: 8,
        recordType: 'OUTPATIENT_INITIAL',
        recordDate: '2026-12-23',
      }),
    ])).toBe(3)
  })

  it('EmrWorkbenchView.createRecord 同日建第 2 份同类型病历时向 createInpatientRecord 传入 recordSeq: 2 并刷新时间轴与患者列表', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: 'doc-1',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-create',
      wardIds: ['101'],
      workspace: 'INPATIENT',
    })
    const existingRecord = recordOf({
      recordId: 'r-existing',
      recordNo: 'EMR-OLD-1',
      recordType: 'DAILY_COURSE',
      title: '日常病程记录（第1份）',
      recordDate: '2026-12-23',
      recordSeq: 1,
      status: 'DRAFT',
      encounterId: 'enc-1',
    })
    const createdRecord = recordOf({
      recordId: 'r-new',
      recordNo: 'EMR-NEW-2',
      recordType: 'DAILY_COURSE',
      title: '日常病程记录（第2份）',
      recordDate: '2026-12-23',
      recordSeq: 2,
      status: 'DRAFT',
      encounterId: 'enc-1',
    })
    let timelineItems = [itemOf(existingRecord)]
    let records = [existingRecord]
    vi.spyOn(emrApi, 'fetchEmrTemplates').mockResolvedValue([{
      templateId: 'tpl-daily',
      code: 'DAILY',
      recordType: 'DAILY_COURSE',
      name: '日常病程记录模板',
      templateVersion: '1.0',
      sectionSchema: {},
      status: 'ACTIVE',
    }])
    const patientsSpy = vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([boxOf({ recordCount: 1 })])
    const timelineSpy = vi.spyOn(emrApi, 'fetchPatientEmrTimeline').mockImplementation(
      async () => timelineOf(timelineItems),
    )
    vi.spyOn(allergyApi, 'getAllergyProfile').mockResolvedValue(allergyOf('NONE_KNOWN'))
    const createSpy = vi.spyOn(emrApi, 'createInpatientRecord').mockImplementation(async (_encounterId, body) => {
      // 模拟后端创建成功：后续列表/时间轴均包含新病历
      expect(body.recordSeq).toBe(2)
      timelineItems = [itemOf(createdRecord), itemOf(existingRecord)]
      records = [createdRecord, existingRecord]
      return createdRecord
    })
    const listSpy = vi.spyOn(emrApi, 'fetchInpatientRecords').mockImplementation(async () => ({
      items: records,
      page: 1,
      size: 50,
      total: records.length,
      pages: 1,
    }))
    vi.spyOn(emrApi, 'fetchEmrRecord').mockImplementation(async (recordId) => (
      recordId === 'r-new' ? createdRecord : existingRecord
    ))
    vi.spyOn(emrApi, 'fetchEmrVersions').mockResolvedValue([])
    vi.spyOn(emrApi, 'fetchEmrConflicts').mockResolvedValue([])
    vi.spyOn(emrApi, 'fetchEmrEvidence').mockResolvedValue([])

    const mounted = captureView()
    const bindings = mounted.bindings
    await vi.waitFor(() => {
      expect(bindings.editor.templates.value).toHaveLength(1)
      expect(bindings.timelineStation.timeline.value).toHaveLength(1)
    })
    expect(bindings.editor.store.category).toBe('INPATIENT')
    expect(bindings.editor.store.encounterId).toBe('enc-1')
    expect(bindings.timelineStation.timeline.value[0]?.record.recordSeq).toBe(1)

    bindings.templateId.value = 'tpl-daily'
    bindings.title.value = '日常病程记录（第2份）'
    bindings.recordDate.value = '2026-12-23'
    bindings.createEncounterId.value = 'enc-1'
    await bindings.createRecord()

    expect(createSpy).toHaveBeenCalledTimes(1)
    const [createEncounterId, createBody, createKey] = createSpy.mock.calls[0] as [
      string,
      emrApi.EmrCreateInpatientBody,
      string,
    ]
    expect(createEncounterId).toBe('enc-1')
    expect(createBody).toMatchObject({
      templateId: 'tpl-daily',
      recordType: 'DAILY_COURSE',
      title: '日常病程记录（第2份）',
      recordDate: '2026-12-23',
      recordSeq: 2,
      creationSource: 'MANUAL',
    })
    expect(typeof createKey).toBe('string')
    expect(createKey.length).toBeGreaterThan(0)
    expect(bindings.createDialogOpen.value).toBe(false)
    expect(bindings.editor.store.current?.recordId).toBe('r-new')
    // 创建成功后同步刷新病历书时间轴与患者列表（fetchEmrPatients >= 2、fetchPatientEmrTimeline >= 3）
    expect(listSpy).toHaveBeenCalled()
    expect(patientsSpy.mock.calls.length).toBeGreaterThanOrEqual(2)
    expect(timelineSpy.mock.calls.length).toBeGreaterThanOrEqual(3)
    expect(bindings.timelineStation.timeline.value.map((item: EmrTimelineItem) => item.record.recordId))
      .toContain('r-new')
    mounted.unmount()
  })

  function captureView() {
    let captured: Record<string, any> | null = null
    const wrapper = defineComponent({
      setup() {
        const target = EmrWorkbenchView as unknown as {
          setup: (props: unknown, ctx: unknown) => Record<string, any>
        }
        captured = target.setup({}, { expose: () => undefined })
        return () => h('div')
      },
    })
    const app = minimalRenderer.createApp(wrapper)
    app.config.warnHandler = () => undefined
    app.provide(ssrContextKey, { modules: new Set<string>() })
    app.mount(hostNode())
    return {
      bindings: captured as unknown as Record<string, any>,
      unmount: () => app.unmount(),
    }
  }

  it('NURSE / HEAD_NURSE 仅可见「登记过敏史」、不可见复核按钮，复核回调不调 reviewAlergy，仍可登记（ALG-02/ALG-03 权限边界）', async () => {
    for (const role of ['NURSE', 'HEAD_NURSE'] as const) {
      // 书本组件显式门控：可登记、不可复核（显式 canConfirmAllergy=false 不被兼容兜底 canReviewAllergy=true 覆盖）
      const html = await renderBookHtml({
        allergyProfile: allergyOf('UNKNOWN', 2, [
          allergyItemOf({ allergyId: 'a-pending', allergenName: '青霉素', status: 'PENDING' }),
        ]),
        canCreateAllergy: true,
        canConfirmAllergy: false,
        canReviewAllergy: true,
      })
      expect(html).toContain('登记过敏史')
      expect(html).not.toContain('确认无已知过敏')
      expect(html).not.toContain('确认该过敏条目')
      expect(html).not.toContain('提交过敏史')

      // 视图层：NURSE/HEAD_NURSE 可登记（ALG-02），不可复核（ALG-03 仅医生）
      setActivePinia(createPinia())
      vi.restoreAllMocks()
      routeState.query = {}
      routeState.path = '/emr'
      const auth = useAuthStore()
      auth.setSession({
        userId: `nurse-${role}`,
        username: role.toLowerCase(),
        roles: [role],
        token: `tok-${role}`,
        wardIds: ['101'],
        workspace: 'INPATIENT',
      })
      let currentBox = boxOf({ allergyStatus: 'UNKNOWN' })
      let currentProfile = allergyOf('UNKNOWN', 2, [
        allergyItemOf({ allergyId: 'a-pending', allergenName: '青霉素', status: 'PENDING' }),
      ])
      vi.spyOn(emrApi, 'fetchEmrPatients').mockImplementation(async () => [currentBox])
      vi.spyOn(emrApi, 'fetchEmrTemplates').mockResolvedValue([])
      vi.spyOn(emrApi, 'fetchPatientEmrTimeline').mockResolvedValue(timelineOf([
        itemOf(recordOf({ recordId: 'r-ret', title: '手术记录', status: 'RETURNED_QC' })),
      ]))
      vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation(async () => currentProfile)
      const reviewSpy = vi.spyOn(allergyApi, 'reviewAllergy')
      const createSpy = vi.spyOn(allergyApi, 'createAllergy').mockImplementation(async () => {
        currentBox = boxOf({ allergyStatus: 'HAS_ALLERGY' })
        currentProfile = allergyOf('HAS_ALLERGY', 3, [
          allergyItemOf({ allergyId: 'a-new', allergenName: '头孢曲松', status: 'PENDING' }),
        ])
        return {
          patientId: '10001',
          allergyId: 'a-new',
          status: 'PENDING',
          allergyStatus: 'UNKNOWN',
          version: 3,
        }
      })

      const mounted = captureView()
      const bindings = mounted.bindings
      await vi.waitFor(() => {
        expect(bindings.timelineStation.allergyProfile.value?.allergyStatus).toBe('UNKNOWN')
      })
      expect(bindings.canReviewAllergy.value).toBe(true)
      expect(bindings.canCreateAllergy.value).toBe(true)
      expect(bindings.canConfirmAllergy.value).toBe(false)

      // 复核回调被权限门控拦截，不触碰 reviewAllergy
      await bindings.confirmNoneKnownAllergy()
      await bindings.confirmAllergyItem('a-pending')
      expect(reviewSpy).not.toHaveBeenCalled()
      expect(bindings.timelineStation.allergyProfile.value?.items[0]?.status).toBe('PENDING')

      // 登记入口仍可调用 ALG-02
      await bindings.createAllergyInline({
        allergenName: ' 头孢曲松 ',
        allergyType: 'DRUG',
        severity: 'MODERATE',
        reaction: ' 皮疹 ',
      })
      expect(createSpy).toHaveBeenCalledTimes(1)
      expect(createSpy.mock.calls[0]?.[0]).toBe('10001')
      expect(createSpy.mock.calls[0]?.[1]).toEqual({
        allergyType: 'DRUG',
        allergenName: '头孢曲松',
        reaction: '皮疹',
        severity: 'MODERATE',
        purpose: 'INPATIENT_RECORD',
        encounterId: 'enc-1',
      })
      expect(String(createSpy.mock.calls[0]?.[2] ?? '').length).toBeGreaterThan(0)
      expect(bindings.timelineStation.allergyProfile.value?.allergyStatus).toBe('HAS_ALLERGY')
      mounted.unmount()
    }
  })

  it('EmrWorkbenchView 内联核实/登记调用 ALG-03/02（版本+用途+encounterId+幂等键）并刷新时间轴/患者列表/红标状态', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: 'doc-1',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-view',
      wardIds: ['101'],
      workspace: 'INPATIENT',
    })
    let currentBox = boxOf({ allergyStatus: 'UNKNOWN' })
    let currentProfile = allergyOf('UNKNOWN', 2)
    const patientsSpy = vi.spyOn(emrApi, 'fetchEmrPatients').mockImplementation(async () => [currentBox])
    vi.spyOn(emrApi, 'fetchEmrTemplates').mockResolvedValue([])
    const timelineSpy = vi.spyOn(emrApi, 'fetchPatientEmrTimeline').mockResolvedValue(timelineOf([
      itemOf(recordOf({ recordId: 'r-ret', title: '手术记录', status: 'RETURNED_QC' })),
    ]))
    const getAllergySpy = vi.spyOn(allergyApi, 'getAllergyProfile').mockImplementation(async () => currentProfile)
    const reviewSpy = vi.spyOn(allergyApi, 'reviewAllergy').mockImplementation(async () => {
      currentBox = boxOf({ allergyStatus: 'NONE_KNOWN' })
      currentProfile = allergyOf('NONE_KNOWN', 3)
      return {
        patientId: '10001',
        allergyStatus: 'NONE_KNOWN',
        version: 3,
        allergyId: null,
        status: null,
        reviewedAt: '2026-12-25T00:00:00Z',
      }
    })
    const createSpy = vi.spyOn(allergyApi, 'createAllergy').mockImplementation(async () => {
      currentBox = boxOf({ allergyStatus: 'HAS_ALLERGY' })
      currentProfile = allergyOf('HAS_ALLERGY', 3, [
        allergyItemOf({ allergyId: 'a-new', allergenName: '头孢曲松', status: 'PENDING' }),
      ])
      return {
        patientId: '10001',
        allergyId: 'a-new',
        status: 'PENDING',
        allergyStatus: 'UNKNOWN',
        version: 3,
      }
    })

    const mounted = captureView()
    const bindings = mounted.bindings

    await vi.waitFor(() => {
      expect(bindings.timelineStation.allergyProfile.value?.allergyStatus).toBe('UNKNOWN')
    })
    expect(bindings.timelineStation.selectedPatientId.value).toBe('10001')
    expect(bindings.bookPages.value).toHaveLength(2)
    expect(bindings.canReviewAllergy.value).toBe(true)
    expect(bindings.canCreateAllergy.value).toBe(true)
    expect(bindings.canConfirmAllergy.value).toBe(true)
    expect(bindings.canSignInpatientEmr.value).toBe(true)
    expect(bindings.focusedRecordId.value).toBe('')

    // 内联「确认无已知过敏」→ ALG-03：version / decision / purpose / encounterId + 幂等键
    await bindings.confirmNoneKnownAllergy()
    expect(reviewSpy).toHaveBeenCalledTimes(1)
    const [reviewPid, reviewBody, reviewKey] = reviewSpy.mock.calls[0] as [string, AllergyReviewRequest, string | undefined]
    expect(reviewPid).toBe('10001')
    expect(reviewBody).toEqual({
      version: 2,
      decision: 'NONE_KNOWN',
      allergyId: null,
      purpose: 'INPATIENT_RECORD',
      encounterId: 'enc-1',
    })
    expect(typeof reviewKey).toBe('string')
    expect(String(reviewKey).length).toBeGreaterThan(0)
    // 成功后刷新时间轴 + 患者列表：第 1 页状态和顶部患者卡片标签同步更新
    expect(bindings.timelineStation.allergyProfile.value?.allergyStatus).toBe('NONE_KNOWN')
    expect(bindings.timelineStation.patients.value[0]?.allergyStatus).toBe('NONE_KNOWN')
    expect(timelineSpy.mock.calls.length).toBeGreaterThanOrEqual(3)
    expect(getAllergySpy.mock.calls.length).toBeGreaterThanOrEqual(3)
    expect(patientsSpy.mock.calls.length).toBeGreaterThanOrEqual(2)

    // 内联「登记过敏史」→ ALG-02：purpose/encounterId + 幂等键
    await bindings.createAllergyInline({
      allergenName: ' 头孢曲松 ',
      allergyType: 'DRUG',
      severity: 'MODERATE',
      reaction: ' 皮疹 ',
    })
    expect(createSpy).toHaveBeenCalledTimes(1)
    const [createPid, createBody, createKey] = createSpy.mock.calls[0] as [string, AllergyCreateRequest, string | undefined]
    expect(createPid).toBe('10001')
    expect(createBody).toEqual({
      allergyType: 'DRUG',
      allergenName: '头孢曲松',
      reaction: '皮疹',
      severity: 'MODERATE',
      purpose: 'INPATIENT_RECORD',
      encounterId: 'enc-1',
    })
    expect(typeof createKey).toBe('string')
    expect(String(createKey).length).toBeGreaterThan(0)
    expect(bindings.timelineStation.allergyProfile.value?.allergyStatus).toBe('HAS_ALLERGY')
    expect(bindings.timelineStation.patients.value[0]?.allergyStatus).toBe('HAS_ALLERGY')

    // 内联「确认该过敏条目」→ ALG-03：CONFIRMED + allergyId + 当前版本
    reviewSpy.mockClear()
    reviewSpy.mockImplementation(async () => {
      currentProfile = allergyOf('HAS_ALLERGY', 4, [
        allergyItemOf({ allergyId: 'a-new', allergenName: '头孢曲松', status: 'CONFIRMED' }),
      ])
      return {
        patientId: '10001',
        allergyStatus: 'HAS_ALLERGY',
        version: 4,
        allergyId: 'a-new',
        status: 'CONFIRMED',
        reviewedAt: '2026-12-25T00:01:00Z',
      }
    })
    await bindings.confirmAllergyItem('a-new')
    expect(reviewSpy).toHaveBeenCalledTimes(1)
    const [, itemReviewBody] = reviewSpy.mock.calls[0] as [string, AllergyReviewRequest, string | undefined]
    expect(itemReviewBody).toEqual({
      version: 3,
      decision: 'CONFIRMED',
      allergyId: 'a-new',
      purpose: 'INPATIENT_RECORD',
      encounterId: 'enc-1',
    })
    expect(bindings.timelineStation.allergyProfile.value?.items[0]?.status).toBe('CONFIRMED')
    mounted.unmount()
  })

  it('EmrWorkbenchView 对 QC_OFFICER 只读：canReviewAllergy=false，内联操作不触发任何过敏写接口', async () => {
    const auth = useAuthStore()
    auth.setSession({
      userId: 'qc-1',
      username: 'demo_qc',
      roles: ['QC_OFFICER'],
      token: 'tok-qc',
      wardIds: ['101'],
      workspace: 'INPATIENT',
    })
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([boxOf({ allergyStatus: 'UNKNOWN' })])
    vi.spyOn(emrApi, 'fetchEmrTemplates').mockResolvedValue([])
    vi.spyOn(emrApi, 'fetchPatientEmrTimeline').mockResolvedValue(timelineOf([
      itemOf(recordOf({ recordId: 'r-ret', status: 'RETURNED_QC' })),
    ]))
    vi.spyOn(allergyApi, 'getAllergyProfile').mockResolvedValue(allergyOf('UNKNOWN', 2, [
      allergyItemOf({ allergyId: 'a-pending', status: 'PENDING' }),
    ]))
    const reviewSpy = vi.spyOn(allergyApi, 'reviewAllergy')
    const createSpy = vi.spyOn(allergyApi, 'createAllergy')

    const mounted = captureView()
    const bindings = mounted.bindings

    await vi.waitFor(() => {
      expect(bindings.timelineStation.allergyProfile.value?.allergyStatus).toBe('UNKNOWN')
    })
    expect(bindings.canReviewAllergy.value).toBe(false)
    expect(bindings.canCreateAllergy.value).toBe(false)
    expect(bindings.canConfirmAllergy.value).toBe(false)
    expect(bindings.canSignInpatientEmr.value).toBe(false)

    await bindings.confirmNoneKnownAllergy()
    await bindings.confirmAllergyItem('a-pending')
    await bindings.createAllergyInline({
      allergenName: '青霉素',
      allergyType: 'DRUG',
      severity: 'MODERATE',
      reaction: '',
    })
    expect(reviewSpy).not.toHaveBeenCalled()
    expect(createSpy).not.toHaveBeenCalled()
    mounted.unmount()
  })
})
