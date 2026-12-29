import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createRenderer, defineComponent, nextTick } from 'vue'
import { useAuthStore } from '../stores/auth'
import * as authApi from '../api/auth'
import * as assistantApi from '../api/assistant'
import { useAssistantProfile } from '../composables/usePersonalAssistant'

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
  createElement() { return hostNode() },
  createText() { return hostNode() },
  createComment() { return hostNode() },
  setText() {},
  setElementText() {},
  parentNode(node) { return node.parent ?? null },
  nextSibling() { return null },
})

describe('useAssistantProfile personal details enrichment', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    const auth = useAuthStore()
    auth.setSession({
      userId: '2137887609777201154',
      username: '演示护士长',
      roles: ['HEAD_NURSE', 'NURSE'],
      token: 'dummy.token.sig',
      wardIds: ['2136419946375458818'],
      departmentId: '211',
      workspace: 'INPATIENT',
    })
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('loads real head nurse profile details from /auth/me alongside memories and audits', async () => {
    vi.spyOn(authApi, 'fetchCurrentUserProfile').mockResolvedValue({
      userId: '2137887609777201154',
      displayName: '演示护士长',
      roles: ['HEAD_NURSE', 'NURSE'],
      workstation: 'INPATIENT',
      accountStatus: 'ENABLED',
      staffType: 'NURSE',
      staffId: '2137887609982722050',
      employeeNo: 'DEMO-HN001',
      title: '护士长',
      nurseType: 'INPATIENT',
      departmentId: '211',
      departmentName: '心血管内科',
      departmentCode: 'DEMO_CARDIO',
      specialty: null,
      specialtyTags: [],
      outpatientEnabled: null,
      departments: [],
      wardScopeType: 'SCOPED',
      wards: [{ wardId: '2136419946375458818', wardCode: 'W01', wardName: '心血管内科病区', location: '住院部3层' }],
    })
    vi.spyOn(assistantApi, 'fetchAssistantMemories').mockResolvedValue([])
    vi.spyOn(assistantApi, 'fetchAssistantAudits').mockResolvedValue([])

    let exposed!: ReturnType<typeof useAssistantProfile>
    const Harness = defineComponent({
      setup() {
        exposed = useAssistantProfile()
        return () => null
      },
    })

    const app = minimalRenderer.createApp(Harness)
    app.mount(hostNode())
    await nextTick()
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(exposed.displayName.value).toBe('演示护士长')
    expect(exposed.accountStatusLabel.value).toBe('在职 · 正常启用')
    expect(exposed.staffCategoryLabel.value).toBe('护理人员')
    expect(exposed.practiceTypeLabel.value).toBe('住院护士')
    expect(exposed.departmentDisplay.value).toBe('心血管内科（DEMO_CARDIO）')
    expect(exposed.wardScopeLabel.value).toBe('指定管辖病区')
    expect(exposed.profile.value?.employeeNo).toBe('DEMO-HN001')
    expect(exposed.capabilityTags.value).toContain('入院接收与排床')
    expect(exposed.capabilityTags.value).toContain('医嘱校对与执行')
    app.unmount()
  })

  it('falls back cleanly to auth store info when /auth/me fails', async () => {
    vi.spyOn(authApi, 'fetchCurrentUserProfile').mockRejectedValue(new Error('network'))
    vi.spyOn(assistantApi, 'fetchAssistantMemories').mockResolvedValue([])
    vi.spyOn(assistantApi, 'fetchAssistantAudits').mockResolvedValue([])

    let exposed!: ReturnType<typeof useAssistantProfile>
    const Harness = defineComponent({
      setup() {
        exposed = useAssistantProfile()
        return () => null
      },
    })

    const app = minimalRenderer.createApp(Harness)
    app.mount(hostNode())
    await nextTick()
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(exposed.displayName.value).toBe('演示护士长')
    expect(exposed.departmentDisplay.value).toBe('科室编号 211')
    expect(exposed.roleDisplay.value).toBe('护士长 / 护士')
    app.unmount()
  })
})
