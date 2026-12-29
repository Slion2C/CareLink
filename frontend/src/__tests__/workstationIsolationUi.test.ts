import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '../stores/auth'
import { JwtRejected, parseAccessToken } from '../utils/jwt'
import {
  inpatientManualTokenError,
  outpatientManualTokenError,
} from '../utils/workstation'
import { lockedEmrTrack, useEmrEditor } from '../composables/useEmrEditor'
import { OUTPATIENT_DOCTOR_ROLES } from '../types/api'

vi.mock('vue-router', async () => {
  const actual = await vi.importActual<typeof import('vue-router')>('vue-router')
  return {
    ...actual,
    useRoute: () => ({
      query: {
        category: 'INPATIENT',
        encounterId: '',
        registrationId: '',
        recordId: '',
      },
    }),
    useRouter: () => ({
      push: vi.fn(),
      replace: vi.fn(),
    }),
  }
})

function segment(value: unknown): string {
  const bytes = new TextEncoder().encode(JSON.stringify(value))
  let binary = ''
  bytes.forEach((byte) => {
    binary += String.fromCharCode(byte)
  })
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

function tokenFor(payload: Record<string, unknown>): string {
  return `${segment({ alg: 'HS256' })}.${segment(payload)}.sig`
}

function memoryStorage() {
  const data = new Map<string, string>()
  return {
    getItem(key: string) {
      return data.has(key) ? data.get(key) ?? null : null
    },
    setItem(key: string, value: string) {
      data.set(key, value)
    },
    removeItem(key: string) {
      data.delete(key)
    },
    clear() {
      data.clear()
    },
  }
}

describe('Workstation isolation UI & session guards', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('renders isolated outpatient and inpatient shell menus and brand without top-bar workstation switch buttons', () => {
    const shell = readFileSync(new URL('../components/AppShell.vue', import.meta.url), 'utf8')
    expect(shell).toContain("auth.isOutpatientWorkspace ? '门诊医生站' : '住院病历助手'")
    expect(shell).toContain('OUTPATIENT_LOGIN_ROLES')
    expect(shell).toContain('门诊医生站')
    expect(shell).toContain('门诊问病')
    expect(shell).toContain('门诊电子病历')
    expect(shell).not.toContain('切换至住院工作站')
    expect(shell).not.toContain('切换至门诊医生站')
    expect(shell).toContain("auth.isOutpatientWorkspace ? '/login/outpatient' : '/login'")
    expect(shell).toContain('!auth.isInpatientWorkspace')
  })

  it('rejects conflicting manual JWT workstations and non-doctor outpatient tokens', () => {
    const now = 1_800_000_000
    const base = {
      sub: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      wards: [],
      departmentId: '1001',
      exp: now + 600,
    }
    const outpatient = parseAccessToken(tokenFor({ ...base, workstation: 'OUTPATIENT' }), now)
    const inpatient = parseAccessToken(tokenFor({ ...base, workstation: 'INPATIENT' }), now)
    const legacy = parseAccessToken(tokenFor(base), now)

    expect(inpatientManualTokenError(outpatient)).toBe('该令牌为门诊医生站专用，请前往门诊医生站登录')
    expect(inpatientManualTokenError(inpatient)).toBeNull()
    expect(inpatientManualTokenError(legacy)).toBeNull()

    expect(outpatientManualTokenError(inpatient)).toBe('该令牌为住院工作站专用，请前往住院工作站登录')
    expect(outpatientManualTokenError({
      roles: ['ATTENDING'],
      workstation: null,
    })).toBeNull()
    expect(outpatientManualTokenError({
      roles: ['ADMIN', 'ATTENDING'],
      workstation: 'OUTPATIENT',
    })).toBeTruthy()
    expect(outpatientManualTokenError({
      roles: ['NURSE'],
      workstation: 'OUTPATIENT',
    })).toBeTruthy()
    // DOCTOR 为门诊准入基础角色；纯 EXAM_DOCTOR/PHARMACIST 被拒，组合叠加 DOCTOR 可进
    expect(outpatientManualTokenError({
      roles: ['DOCTOR'],
      workstation: 'OUTPATIENT',
    })).toBeNull()
    expect(outpatientManualTokenError({
      roles: ['DOCTOR', 'EXAM_DOCTOR'],
      workstation: 'OUTPATIENT',
    })).toBeNull()
    for (const role of ['EXAM_DOCTOR', 'PHARMACIST'] as const) {
      expect(outpatientManualTokenError({
        roles: [role],
        workstation: 'OUTPATIENT',
      })).toBeTruthy()
    }
    expect(() => parseAccessToken(tokenFor({ ...base, workstation: 'UNKNOWN' }), now))
      .toThrow(JwtRejected)

    const outpatientLogin = readFileSync(new URL('../views/OutpatientLoginView.vue', import.meta.url), 'utf8')
    const inpatientLogin = readFileSync(new URL('../views/LoginView.vue', import.meta.url), 'utf8')
    expect(outpatientLogin).toContain("demo.loginAs(role, 'OUTPATIENT')")
    expect(outpatientLogin).toContain("workspace: 'OUTPATIENT'")
    expect(outpatientLogin).toContain('前往住院工作站登录')
    expect(outpatientLogin).toContain('OUTPATIENT_LOGIN_ROLES')
    expect(inpatientLogin).toContain("demo.loginAs(role, 'INPATIENT')")
    expect(inpatientLogin).toContain("workspace: 'INPATIENT'")
    expect(inpatientLogin).toContain('前往门诊医生站登录')
    expect(inpatientLogin).toContain('住院工作站 · 住院病历助手')
    expect(OUTPATIENT_DOCTOR_ROLES).toEqual(['DOCTOR', 'RESIDENT', 'ATTENDING', 'CHIEF'])
  })

  it('persists and restores workspace in sessionStorage', () => {
    const storage = memoryStorage()
    vi.stubGlobal('sessionStorage', storage)
    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      wardIds: [],
      departmentId: '1001',
      workspace: 'OUTPATIENT',
    })
    const stored = JSON.parse(storage.getItem('carelink.inpatient.session') ?? '{}') as {
      workspace?: string
    }
    expect(stored.workspace).toBe('OUTPATIENT')

    setActivePinia(createPinia())
    const restored = useAuthStore()
    expect(restored.workspace).toBe('OUTPATIENT')
    expect(restored.isOutpatientWorkspace).toBe(true)
    expect(restored.isInpatientWorkspace).toBe(false)
    restored.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-ip',
      wardIds: ['W01'],
      workspace: 'INPATIENT',
    })
    expect(restored.isInpatientWorkspace).toBe(true)
    restored.clearSession()
    expect(restored.workspace).toBeNull()
  })

  it('locks EmrEditor track to workspace and hides AI drawer in outpatient workspace', () => {
    expect(lockedEmrTrack('OUTPATIENT')).toBe('OUTPATIENT')
    expect(lockedEmrTrack('INPATIENT')).toBe('INPATIENT')
    expect(lockedEmrTrack(null)).toBeNull()

    const auth = useAuthStore()
    auth.setSession({
      userId: '90003',
      username: 'demo_attending',
      roles: ['ATTENDING'],
      token: 'tok-op',
      workspace: 'OUTPATIENT',
    })
    const editor = useEmrEditor()
    expect(editor.lockedTrack.value).toBe('OUTPATIENT')
    expect(editor.store.category).toBe('OUTPATIENT')
    // 即便外部试图改轨，也会被锁定回门诊轨道。
    editor.store.setCategory('INPATIENT')
    expect(editor.store.category).toBe('OUTPATIENT')

    const emrSource = readFileSync(new URL('../composables/useEmrEditor.ts', import.meta.url), 'utf8')
    expect(emrSource).toContain('const next = lockedTrack.value ?? queryTrack')
    const view = readFileSync(new URL('../views/EmrWorkbenchView.vue', import.meta.url), 'utf8')
    expect(view).toContain('v-if="!lockedTrack"')
    expect(view).toContain('<AiAssistantDrawer v-if="!auth.isOutpatientWorkspace"')
    expect(view).toContain('v-if="canUseAiAssistant"')

    const consultationView = readFileSync(new URL('../views/ConsultationView.vue', import.meta.url), 'utf8')
    expect(consultationView).toContain('v-if="!page.lockedTrack.value"')
  })
})
