import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { ROLE_CODES, type RoleCode } from '../types/api'
import { sessionTokenUsable } from '../utils/jwt'

const SESSION_KEY = 'carelink.inpatient.session'

export interface AuthSession {
  userId: string
  username: string
  roles: readonly RoleCode[]
  token: string
  wardIds?: readonly string[]
  departmentId?: string | null
}

interface StoredSession {
  userId: string
  username: string
  roles: RoleCode[]
  token: string
  wardIds: string[]
  departmentId: string | null
}

export const useAuthStore = defineStore('auth', () => {
  const restored = readSession()
  const userId = ref<string | null>(restored?.userId ?? null)
  const username = ref<string | null>(restored?.username ?? null)
  const roles = ref<RoleCode[]>(restored?.roles ?? [])
  const token = ref<string | null>(restored?.token ?? null)
  const wardIds = ref<string[]>(restored?.wardIds ?? [])
  const departmentId = ref<string | null>(restored?.departmentId ?? null)

  const isAuthenticated = computed(() => Boolean(token.value))
  const canSignEmr = computed(() => hasRole('ATTENDING') || hasRole('CHIEF'))
  const canApproveOverflowTemporaryBed = computed(() => hasRole('CHIEF'))
  const canManageConfig = computed(() => hasRole('ADMIN'))

  function setSession(session: AuthSession) {
    userId.value = session.userId
    username.value = session.username
    roles.value = [...session.roles]
    token.value = session.token
    wardIds.value = [...(session.wardIds ?? [])]
    departmentId.value = session.departmentId ?? null
    writeSession()
  }

  function clearSession() {
    userId.value = null
    username.value = null
    roles.value = []
    token.value = null
    wardIds.value = []
    departmentId.value = null
    try {
      sessionStorage.removeItem(SESSION_KEY)
    } catch {
      // 存储不可用时只清内存会话。
    }
  }

  function hasRole(role: RoleCode) {
    return roles.value.includes(role)
  }

  function writeSession() {
    if (!token.value || !userId.value || !username.value) {
      return
    }
    const payload: StoredSession = {
      userId: userId.value,
      username: username.value,
      roles: [...roles.value],
      token: token.value,
      wardIds: [...wardIds.value],
      departmentId: departmentId.value,
    }
    try {
      sessionStorage.setItem(SESSION_KEY, JSON.stringify(payload))
    } catch {
      // 配额或隐私模式下忽略持久化失败。
    }
  }

  return {
    userId,
    username,
    roles,
    token,
    wardIds,
    departmentId,
    isAuthenticated,
    canSignEmr,
    canApproveOverflowTemporaryBed,
    canManageConfig,
    setSession,
    clearSession,
    hasRole,
  }
})

export function homePathFor(roles: readonly RoleCode[]): string {
  return roles.includes('ADMIN') ? '/config' : '/'
}

function readSession(): StoredSession | null {
  try {
    const raw = sessionStorage.getItem(SESSION_KEY)
    if (!raw) {
      return null
    }
    const parsed = JSON.parse(raw) as Partial<StoredSession>
    if (typeof parsed.token !== 'string' || !sessionTokenUsable(parsed.token)) {
      return null
    }
    if (typeof parsed.userId !== 'string' || typeof parsed.username !== 'string') {
      return null
    }
    const roles = Array.isArray(parsed.roles)
      ? parsed.roles.filter((role): role is RoleCode => ROLE_CODES.includes(role as RoleCode))
      : []
    return {
      userId: parsed.userId,
      username: parsed.username,
      roles,
      token: parsed.token,
      wardIds: Array.isArray(parsed.wardIds) ? parsed.wardIds.filter((id) => typeof id === 'string') : [],
      departmentId: typeof parsed.departmentId === 'string' ? parsed.departmentId : null,
    }
  } catch {
    return null
  }
}
