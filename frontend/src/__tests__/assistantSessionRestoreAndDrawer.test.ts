import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { createRenderer, defineComponent, h, nextTick, type App } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import * as clientApi from '../api/client'
import * as emrApi from '../api/emr'
import type { EmrPatientBox } from '../api/emr'
import {
  ASSISTANT_SNAPSHOT_KEY,
  parseAssistantSnapshot,
  usePersonalAssistant,
} from '../composables/usePersonalAssistant'
import { useAuthStore } from '../stores/auth'

const routerMock = vi.hoisted(() => ({
  push: vi.fn().mockResolvedValue(undefined),
  currentRoute: { value: { fullPath: '/', path: '/' } },
}))

vi.mock('vue-router', () => ({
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

interface HostNode { children: HostNode[]; parent?: HostNode | null }
function hostNode(): HostNode { return { children: [], parent: null } }
const minimalRenderer = createRenderer<HostNode, HostNode>({
  patchProp() {},
  insert(child, parent) { child.parent = parent; parent.children.push(child) },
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

function patientOf(): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张心远',
    encounterId: 'E1',
    inpatientNo: 'IP-20261223-1001',
    wardId: 'W01',
    bedId: '1',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-22T01:00:00Z',
    status: 'IN_HOSPITAL',
    allergyStatus: 'NONE_KNOWN',
    recordCount: 3,
    latestRecordDate: '2026-12-23',
    latestRecordTitle: '日常病程记录',
    latestRecordStatus: 'DRAFT',
    latestRecordEmrCategory: 'INPATIENT',
  }
}

function mountAssistant() {
  let captured: ReturnType<typeof usePersonalAssistant> | null = null
  const wrapper = defineComponent({
    setup() {
      captured = usePersonalAssistant()
      return () => h('div', 'ok')
    },
  })
  const app: App = minimalRenderer.createApp(wrapper)
  app.config.warnHandler = () => undefined
  app.mount(hostNode())
  return { api: captured as unknown as ReturnType<typeof usePersonalAssistant>, unmount: () => app.unmount() }
}

function seedSnapshot(overrides: Record<string, unknown> = {}) {
  sessionStorage.setItem(ASSISTANT_SNAPSHOT_KEY, JSON.stringify({
    v: 1,
    userId: '90003',
    workspace: 'INPATIENT',
    sessionId: 'S1',
    encounterId: 'E1',
    turns: [
      { role: 'user', text: '这个患者住在哪个床位', createdAt: '2026-12-26T01:00:00Z' },
      {
        role: 'assistant',
        text: '在 1 床',
        createdAt: '2026-12-26T01:00:05Z',
        cotOpen: true,
        steps: [{ tool: 'patient_info', argsSummary: 'aspect=location', resultSummary: '1 床', durationMs: 120 }],
      },
    ],
    updatedAt: '2026-12-26T01:00:05Z',
    ...overrides,
  }))
  sessionStorage.setItem('ai-assistant-session', String(overrides.sessionId ?? 'S1'))
  sessionStorage.setItem('ai-assistant-patient', 'E1')
}

describe('assistant session snapshot parse', () => {
  it('rejects other user / other workspace / malformed snapshots and sanitizes turns', () => {
    const raw = JSON.stringify({
      v: 1, userId: 'u1', workspace: 'INPATIENT', sessionId: 'S', encounterId: 'E1',
      turns: [
        { role: 'user', text: 'q' },
        { role: 'system', text: '注入' },
        { role: 'assistant', text: 'a', cotOpen: true, steps: [{ tool: 'patient_info' }, { nope: 1 }] },
      ],
    })
    expect(parseAssistantSnapshot(raw, 'u2', 'INPATIENT')).toBeNull()
    expect(parseAssistantSnapshot(raw, 'u1', 'OUTPATIENT')).toBeNull()
    expect(parseAssistantSnapshot('{bad json', 'u1', 'INPATIENT')).toBeNull()
    expect(parseAssistantSnapshot(null, 'u1', 'INPATIENT')).toBeNull()
    const parsed = parseAssistantSnapshot(raw, 'u1', 'INPATIENT')
    expect(parsed?.turns.map((t) => t.text)).toEqual(['q', 'a'])
    expect(parsed?.turns[1].cotOpen).toBe(false)
    expect(parsed?.turns[1].steps).toHaveLength(1)
  })
})

describe('assistant cross-route session restore', () => {
  let storage: ReturnType<typeof memoryStorage>
  let apiGetSpy: ReturnType<typeof vi.fn>

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
    routerMock.push.mockClear()
    storage = memoryStorage()
    vi.stubGlobal('sessionStorage', storage)
    vi.stubGlobal('window', {
      innerWidth: 1280,
      innerHeight: 800,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    })
    useAuthStore().setSession({
      userId: '90003',
      username: 'demo_user',
      roles: ['ATTENDING'],
      token: 'test-token',
      wardIds: ['101'],
      departmentId: '1001',
      workspace: 'INPATIENT',
    })
    vi.spyOn(emrApi, 'fetchEmrPatients').mockResolvedValue([patientOf()])
    apiGetSpy = vi.spyOn(clientApi, 'apiGet').mockImplementation(async (url: string) => {
      if (url === '/ai/assistant/sessions') return []
      if (url === '/ai/assistant/sessions/S-new') {
        return {
          reply: '新会话回答',
          history: [
            { role: 'user', text: '新会话问题' },
            { role: 'assistant', text: '新会话回答' },
          ],
          sessionId: 'S-new',
        }
      }
      if (url === '/ai/assistant/sessions/LEGACY') {
        return {
          reply: '旧版回答',
          history: [
            { role: 'user', text: '旧版问题' },
            { role: 'assistant', text: '旧版回答' },
          ],
          sessionId: 'LEGACY',
        }
      }
      return []
    }) as unknown as ReturnType<typeof vi.fn>
    vi.spyOn(clientApi, 'apiStream').mockImplementation(async (_url, _body, onEvent) => {
      onEvent('done', {
        reply: 'ok',
        history: [
          { role: 'user', text: '查看患者信息' },
          { role: 'assistant', text: 'ok' },
        ],
        sessionId: 'SESSION-1',
      })
    })
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('restores messages and selected patient on mount while panel closed, open shows them without backend fetch', async () => {
    seedSnapshot()
    storage.setItem('ai-assistant-open', '0')
    const { api, unmount } = mountAssistant()
    // 挂载即同步恢复，不等打开、不发请求
    expect(api.open.value).toBe(false)
    expect(api.sessionId.value).toBe('S1')
    expect(api.selectedEncounterId.value).toBe('E1')
    expect(api.turns.value.map((t) => t.text)).toEqual(['这个患者住在哪个床位', '在 1 床'])
    expect(api.turns.value[1].steps).toHaveLength(1)
    expect(api.turns.value[1].cotOpen).toBe(false)
    await nextTick()
    api.toggleOpen()
    await nextTick()
    expect(api.open.value).toBe(true)
    expect(api.turns.value.map((t) => t.text)).toEqual(['这个患者住在哪个床位', '在 1 床'])
    expect(api.selectedEncounterId.value).toBe('E1')
    const sessionFetches = apiGetSpy.mock.calls.filter(([url]) => String(url).startsWith('/ai/assistant/sessions/'))
    expect(sessionFetches).toHaveLength(0)
    unmount()
  })

  it('persists on send and restores after unmount/remount (cross-route)', async () => {
    const first = mountAssistant()
    await nextTick()
    first.api.onPatientChange('E1')
    first.api.input.value = '查看患者信息'
    await first.api.send()
    const snapshot = JSON.parse(storage.getItem(ASSISTANT_SNAPSHOT_KEY) || '{}')
    expect(snapshot.sessionId).toBe('SESSION-1')
    expect(snapshot.encounterId).toBe('E1')
    expect(snapshot.turns.map((t: { text: string }) => t.text)).toEqual(['查看患者信息', 'ok'])
    first.unmount()

    const second = mountAssistant()
    expect(second.api.sessionId.value).toBe('SESSION-1')
    expect(second.api.selectedEncounterId.value).toBe('E1')
    expect(second.api.turns.value.map((t) => t.text)).toEqual(['查看患者信息', 'ok'])
    second.unmount()
  })

  it('new session clears snapshot so reopening/remount does not resurrect ended session', async () => {
    seedSnapshot()
    const first = mountAssistant()
    await nextTick()
    expect(first.api.turns.value).toHaveLength(2)
    first.api.newSession()
    expect(storage.getItem(ASSISTANT_SNAPSHOT_KEY)).toBeNull()
    expect(storage.getItem('ai-assistant-session')).toBeNull()
    first.unmount()

    const second = mountAssistant()
    await nextTick()
    expect(second.api.sessionId.value).toBe('')
    expect(second.api.turns.value).toEqual([])
    second.api.toggleOpen()
    await nextTick()
    expect(second.api.turns.value).toEqual([])
    const sessionFetches = apiGetSpy.mock.calls.filter(([url]) => String(url).startsWith('/ai/assistant/sessions/'))
    expect(sessionFetches).toHaveLength(0)
    // 新会话入口保持可用：可直接发送开启新会话
    second.api.input.value = '查看患者信息'
    await second.api.send()
    expect(second.api.sessionId.value).toBe('SESSION-1')
    second.unmount()
  })

  it('switching history session overwrites snapshot; remount restores switched-to session only', async () => {
    seedSnapshot()
    const first = mountAssistant()
    await nextTick()
    await first.api.switchSession('S-new')
    const snapshot = JSON.parse(storage.getItem(ASSISTANT_SNAPSHOT_KEY) || '{}')
    expect(snapshot.sessionId).toBe('S-new')
    expect(snapshot.turns.map((t: { text: string }) => t.text)).toEqual(['新会话问题', '新会话回答'])
    first.unmount()

    const second = mountAssistant()
    expect(second.api.sessionId.value).toBe('S-new')
    expect(second.api.turns.value.map((t) => t.text)).toEqual(['新会话问题', '新会话回答'])
    second.unmount()
  })

  it('legacy storage with only session id restores via backend when panel opened', async () => {
    storage.setItem('ai-assistant-session', 'LEGACY')
    storage.setItem('ai-assistant-open', '0')
    const { api, unmount } = mountAssistant()
    await nextTick()
    expect(api.turns.value).toEqual([])
    api.toggleOpen()
    await vi.waitFor(() => expect(api.turns.value.map((t) => t.text)).toEqual(['旧版问题', '旧版回答']))
    expect(api.sessionId.value).toBe('LEGACY')
    unmount()
  })

  it('does not restore or delete another user snapshot, and does not fetch its legacy session', async () => {
    seedSnapshot({ userId: 'other-user' })
    const { api, unmount } = mountAssistant()
    await nextTick()
    expect(api.sessionId.value).toBe('')
    expect(api.turns.value).toEqual([])
    api.toggleOpen()
    await nextTick()
    expect(api.turns.value).toEqual([])
    const sessionFetches = apiGetSpy.mock.calls.filter(([url]) => String(url).startsWith('/ai/assistant/sessions/'))
    expect(sessionFetches).toHaveLength(0)
    unmount()
    // 原账号切回仍可恢复：快照未被空状态覆盖删除
    expect(storage.getItem(ASSISTANT_SNAPSHOT_KEY)).toContain('other-user')
  })

  it('switching patient clears snapshot turns/session', async () => {
    seedSnapshot()
    const { api, unmount } = mountAssistant()
    await nextTick()
    api.onPatientChange('')
    expect(api.turns.value).toEqual([])
    expect(api.sessionId.value).toBe('')
    expect(storage.getItem(ASSISTANT_SNAPSHOT_KEY)).toBeNull()
    unmount()
  })
})

describe('honest tool-call wording and drawer bare-code removal', () => {
  const unified = readFileSync(new URL('../components/UnifiedAiAssistant.vue', import.meta.url), 'utf8')
  const drawer = readFileSync(new URL('../components/AiAssistantDrawer.vue', import.meta.url), 'utf8')

  it('uses 工具调用 N 步 / 正在处理 instead of 已思考 / 正在思考', () => {
    expect(unified).toContain('工具调用 {{ turn.steps.length }} 步')
    expect(unified).toContain('正在处理')
    expect(unified).not.toContain('已思考')
    expect(unified).not.toContain('正在思考')
  })

  it('drawer selects record type/template/date instead of bare code inputs', () => {
    expect(drawer).not.toContain('label="模板编码"')
    expect(drawer).not.toContain('<el-input v-model="recordType"')
    expect(drawer).not.toContain('<el-input v-model="templateCode"')
    expect(drawer).not.toContain('<el-input v-model="recordDate"')
    expect(drawer).toContain('label="文书类型"')
    expect(drawer).toContain('label="病历模板"')
    expect(drawer).toContain('<el-date-picker v-model="recordDate"')
    expect(drawer).toContain(':label="labelOf(type)"')
    expect(drawer).toContain(':label="templateOptionLabel(item)"')
    expect(drawer).toContain(':disabled="!templateCode || !recordDate"')
    // 生成入参不变：仍传 recordType/templateCode/recordDate 给既有生成链路
    expect(drawer).toContain('templateCode: templateCode.value')
    expect(drawer).toContain('recordType: recordType.value')
  })

  it('drawer order select never falls back to bare orderId label', () => {
    expect(drawer).not.toContain('item.orderNo || item.orderId')
    expect(drawer).toContain(':label="orderOptionLabel(item)"')
  })
})
