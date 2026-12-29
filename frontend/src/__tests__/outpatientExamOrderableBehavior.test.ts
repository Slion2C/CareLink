import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createRenderer,
  createSSRApp,
  defineComponent,
  h,
  shallowReactive,
  ssrContextKey,
  type App,
} from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createPinia, setActivePinia } from 'pinia'
import { ElMessage } from 'element-plus'
import { ApiError } from '../api/client'
import { InpatientErrorCode } from '../types/api'
import * as examApi from '../api/outpatientExam'
import type { ExamCatalogItem, ExamCatalogPage } from '../api/outpatientExam'
import { useOutpatientExam } from '../composables/useOutpatientExam'
import { useAuthStore } from '../stores/auth'
import OutpatientExamPanel from '../components/outpatient/OutpatientExamPanel.vue'

function itemOf(overrides: Partial<ExamCatalogItem> = {}): ExamCatalogItem {
  return {
    medicalTechnologyId: '35',
    techName: '胸部CT',
    techType: 'CHECK',
    techPrice: 260,
    requiredEquipType: 'CT',
    departmentId: '1001',
    enabled: true,
    orderable: true,
    unavailableReason: null,
    ...overrides,
  }
}

function pageOf(items: ExamCatalogItem[]): ExamCatalogPage {
  return { items, page: 1, size: 50, total: items.length }
}

interface HostNode {
  kind: string
  tag?: string
  text?: string
  children: HostNode[]
  parent?: HostNode | null
}

function hostNode(tag = ''): HostNode {
  return { kind: tag ? 'element' : 'node', tag, children: [], parent: null }
}

const minimalRenderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) {
    child.parent = parent
    parent.children.push(child)
  },
  remove(child) {
    if (!child.parent) {
      return
    }
    const index = child.parent.children.indexOf(child)
    if (index >= 0) {
      child.parent.children.splice(index, 1)
    }
    child.parent = null
  },
  createElement(tag) {
    return hostNode(tag)
  },
  createText(text) {
    const node = hostNode()
    node.kind = 'text'
    node.text = text
    return node
  },
  createComment(text) {
    const node = hostNode()
    node.kind = 'comment'
    node.text = text
    return node
  },
  setText(node, text) {
    node.text = text
  },
  setElementText() {},
  parentNode(node) {
    return node.parent ?? null
  },
  nextSibling() {
    return null
  },
})

function registerElementStubs(app: App) {
  app.component('ElAlert', defineComponent({
    name: 'ElAlert',
    inheritAttrs: false,
    props: { title: { type: String, default: '' } },
    setup(props, { attrs }) {
      return () => h('div', { 'data-alert': String(attrs.type ?? '') }, props.title)
    },
  }))
  app.component('ElButton', defineComponent({
    name: 'ElButton',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('button', { ...attrs, type: 'button' }, slots.default?.())
    },
  }))
  app.component('ElInput', defineComponent({
    name: 'ElInput',
    inheritAttrs: false,
    props: { modelValue: { type: [String, Number], default: '' } },
    setup(props, { attrs }) {
      return () => h('input', { ...attrs, value: props.modelValue })
    },
  }))
  app.component('ElTag', defineComponent({
    name: 'ElTag',
    inheritAttrs: false,
    setup(_, { slots }) {
      return () => h('span', slots.default?.())
    },
  }))
  app.component('ElCard', defineComponent({
    name: 'ElCard',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('section', [
        h('header', String(attrs.header ?? '')),
        slots.default?.(),
      ])
    },
  }))
  app.component('ElForm', defineComponent({
    name: 'ElForm',
    inheritAttrs: false,
    setup(_, { slots }) {
      return () => h('form', slots.default?.())
    },
  }))
  app.component('ElFormItem', defineComponent({
    name: 'ElFormItem',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('div', { 'data-label': String(attrs.label ?? '') }, slots.default?.())
    },
  }))
  app.component('ElInputNumber', defineComponent({
    name: 'ElInputNumber',
    inheritAttrs: false,
    props: { modelValue: { type: Number, default: 0 } },
    setup(props) {
      return () => h('input', { type: 'number', value: props.modelValue })
    },
  }))
  for (const name of [
    'ElRadioGroup', 'ElRadioButton', 'ElSelect', 'ElOption',
    'ElDescriptions', 'ElDescriptionsItem', 'ElTable', 'ElTableColumn',
  ]) {
    app.component(name, defineComponent({
      name,
      inheritAttrs: false,
      setup(_, { slots }) {
        return () => h('div', { 'data-stub': name }, slots.default?.())
      },
    }))
  }
}

function mountPanel(station: ReturnType<typeof useOutpatientExam>) {
  const props = shallowReactive({
    station,
    registrationId: '60001',
    patientId: '10001',
  })
  let captured: Record<string, any> | null = null
  const wrapper = defineComponent({
    setup() {
      const target = OutpatientExamPanel as unknown as {
        setup: (props: unknown, ctx: unknown) => Record<string, any>
      }
      captured = target.setup(props, { expose: () => undefined })
      return () => h('div', 'ok')
    },
  })
  const app = minimalRenderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.provide(ssrContextKey, { modules: new Set<string>() })
  registerElementStubs(app)
  app.mount(hostNode('root'))
  return {
    bindings: captured as unknown as Record<string, any>,
    props,
    unmount: () => app.unmount(),
  }
}

async function renderPanelHtml(
  bindings: Record<string, any>,
  station: ReturnType<typeof useOutpatientExam>,
  pinia: ReturnType<typeof createPinia>,
) {
  const replay = defineComponent({
    props: {
      station: { type: Object, required: true },
      registrationId: { type: String, default: '' },
      patientId: { type: String, default: '' },
    },
    setup: () => bindings,
    ssrRender: (OutpatientExamPanel as any).ssrRender,
  } as any)
  const root = defineComponent({
    setup() {
      return () => h(replay, { station, registrationId: '60001', patientId: '10001' })
    },
  })
  const app = createSSRApp(root)
  app.config.warnHandler = () => undefined
  app.use(pinia)
  registerElementStubs(app)
  return renderToString(app)
}

function buttonSegments(html: string): string[] {
  return html.match(/<button[^>]*>[\s\S]*?<\/button>/g) ?? []
}

describe('Outpatient exam orderable catalog behavior', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'warning').mockImplementation((() => undefined) as never)
    vi.spyOn(ElMessage, 'success').mockImplementation((() => undefined) as never)
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('loads catalog on mount, shows orderable and unavailable items with Chinese reasons, and disables unavailable buttons', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_doctor',
      roles: ['DOCTOR'],
      token: 'tok-outpatient',
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })
    const page = pageOf([
      itemOf(),
      itemOf({ medicalTechnologyId: '36', techName: '心电图', techPrice: 45, requiredEquipType: 'ECG' }),
      itemOf({
        medicalTechnologyId: '37',
        techName: '核磁共振',
        techPrice: 580,
        requiredEquipType: 'MRI',
        orderable: false,
        unavailableReason: 'ALL_EQUIPMENT_MAINTENANCE',
      }),
      itemOf({
        medicalTechnologyId: '38',
        techName: '骨密度测定',
        techPrice: 120,
        requiredEquipType: 'BMD',
        orderable: false,
        unavailableReason: 'NO_EQUIPMENT',
      }),
      itemOf({
        medicalTechnologyId: '99',
        techName: '停用项目',
        techPrice: 10,
        enabled: false,
        orderable: false,
        unavailableReason: 'DISABLED',
      }),
    ])
    const catalogSpy = vi.spyOn(examApi, 'fetchExamCatalog').mockResolvedValue(page)

    const station = useOutpatientExam()
    const mounted = mountPanel(station)
    await vi.waitFor(() => {
      expect(station.catalogItems.value).toHaveLength(5)
      expect(station.catalogLoading.value).toBe(false)
    })
    expect(catalogSpy).toHaveBeenCalledTimes(1)
    expect(catalogSpy).toHaveBeenCalledWith({ enabled: true, page: 1, size: 50 })

    const html = await renderPanelHtml(mounted.bindings, station, pinia)
    const buttons = buttonSegments(html)
    const ctButton = buttons.find((text) => text.includes('胸部CT'))
    const mriButton = buttons.find((text) => text.includes('核磁共振'))
    const bmdButton = buttons.find((text) => text.includes('骨密度测定'))
    const disabledButton = buttons.find((text) => text.includes('停用项目'))

    expect(ctButton).toContain('可开')
    expect(ctButton).toContain('260')
    expect(ctButton).not.toContain('disabled')
    expect(mriButton).toContain('disabled')
    expect(mriButton).toContain('不可开 · 仪器全部维修')
    expect(bmdButton).toContain('disabled')
    expect(bmdButton).toContain('不可开 · 无可用仪器')
    expect(disabledButton).toContain('disabled')
    expect(disabledButton).toContain('不可开 · 项目已停用')
    expect(html).toContain('刷新可开状态')

    mounted.unmount()
    station.dispose()
  })

  it('adds an orderable catalog item to the detail list and ignores clicks on unavailable items', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_doctor',
      roles: ['DOCTOR'],
      token: 'tok-outpatient',
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })
    vi.spyOn(examApi, 'fetchExamCatalog').mockResolvedValue(pageOf([
      itemOf(),
      itemOf({
        medicalTechnologyId: '37',
        techName: '核磁共振',
        techPrice: 580,
        requiredEquipType: 'MRI',
        orderable: false,
        unavailableReason: 'ALL_EQUIPMENT_MAINTENANCE',
      }),
    ]))

    const station = useOutpatientExam()
    const mounted = mountPanel(station)
    const bindings = mounted.bindings
    await vi.waitFor(() => expect(station.catalogItems.value).toHaveLength(2))

    const ct = station.catalogItems.value.find((item) => item.medicalTechnologyId === '35')!
    const mri = station.catalogItems.value.find((item) => item.medicalTechnologyId === '37')!
    bindings.toggleCatalogItem(ct)
    expect(bindings.createForm.items).toHaveLength(1)
    expect(bindings.createForm.items[0]).toMatchObject({
      medicalTechnologyId: '35',
      examType: 'CHECK',
      quantity: 1,
    })

    bindings.toggleCatalogItem(mri)
    expect(bindings.createForm.items).toHaveLength(1)
    expect(bindings.createForm.items[0].medicalTechnologyId).toBe('35')

    mounted.unmount()
    station.dispose()
  })

  it('shows backend conflict message, auto-refreshes catalog on 50005/50001, and removes unavailable detail rows', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_doctor',
      roles: ['DOCTOR'],
      token: 'tok-outpatient',
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })

    const catalogSpy = vi.spyOn(examApi, 'fetchExamCatalog')
      .mockResolvedValueOnce(pageOf([
        itemOf(),
        itemOf({ medicalTechnologyId: '36', techName: '心电图', techPrice: 45 }),
      ]))
      .mockResolvedValue(pageOf([
        itemOf({
          medicalTechnologyId: '35',
          techName: '胸部CT',
          orderable: false,
          unavailableReason: 'ALL_EQUIPMENT_MAINTENANCE',
        }),
        itemOf({ medicalTechnologyId: '36', techName: '心电图', techPrice: 45 }),
      ]))

    const conflictMessage = '检查项目当前关联仪器全部在维修，暂不可开: 胸部CT(35)'
    const disabledMessage = '检查项目已停用: 36'
    const createSpy = vi.spyOn(examApi, 'createExamOrder')
      .mockRejectedValueOnce(new ApiError({
        code: InpatientErrorCode.STATE_CONFLICT,
        message: conflictMessage,
        traceId: 'tr-cat-409',
        timestamp: '2026-12-22T00:00:00Z',
      }))
      .mockRejectedValueOnce(new ApiError({
        code: InpatientErrorCode.INVALID_PARAMETER,
        message: disabledMessage,
        traceId: 'tr-cat-400',
        timestamp: '2026-12-22T00:00:00Z',
      }))
    const errorSpy = vi.spyOn(ElMessage, 'error').mockImplementation((() => undefined) as never)

    const station = useOutpatientExam()
    const mounted = mountPanel(station)
    const bindings = mounted.bindings
    await vi.waitFor(() => expect(station.catalogItems.value).toHaveLength(2))

    const ct = station.catalogItems.value.find((item) => item.medicalTechnologyId === '35')!
    const ecg = station.catalogItems.value.find((item) => item.medicalTechnologyId === '36')!
    bindings.payerState.payerUserId = '1002'
    bindings.toggleCatalogItem(ct)
    bindings.toggleCatalogItem(ecg)
    expect(bindings.createForm.items).toHaveLength(2)

    await bindings.createOrder()

    expect(createSpy).toHaveBeenCalledTimes(1)
    expect(errorSpy).toHaveBeenCalledWith(conflictMessage)
    expect(bindings.submitBlockMessage.value).toBe(conflictMessage)
    expect(catalogSpy).toHaveBeenCalledTimes(2)
    expect(catalogSpy).toHaveBeenLastCalledWith({ enabled: true, page: 1, size: 50 })
    const refreshedCt = station.catalogItems.value.find((item) => item.medicalTechnologyId === '35')!
    expect(refreshedCt.orderable).toBe(false)

    bindings.removeUnavailableItems()
    expect(bindings.createForm.items.map((row: { medicalTechnologyId: string }) => row.medicalTechnologyId))
      .toEqual(['36'])
    expect(bindings.submitBlockMessage.value).toBe('')

    await bindings.createOrder()

    expect(createSpy).toHaveBeenCalledTimes(2)
    expect(errorSpy).toHaveBeenCalledWith(disabledMessage)
    expect(bindings.submitBlockMessage.value).toBe(disabledMessage)
    expect(catalogSpy).toHaveBeenCalledTimes(3)
    expect(catalogSpy).toHaveBeenLastCalledWith({ enabled: true, page: 1, size: 50 })

    const html = await renderPanelHtml(bindings, station, pinia)
    expect(html).toContain(disabledMessage)
    expect(html).toContain('移除不可开明细')

    mounted.unmount()
    station.dispose()
  })
})
