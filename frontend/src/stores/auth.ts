import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { ROLE_CODES, type RoleCode, type WorkstationMode } from '../types/api'
import { sessionTokenUsable } from '../utils/jwt'
import { resetAllProactiveNoticeState } from '../composables/proactiveNoticeState'
import { clearClinicalCacheStorage, getActiveClinicalCache } from './clinicalCache'
import { getActiveAiPrefill } from './aiPrefill'

const SESSION_KEY = 'carelink.inpatient.session'

export interface AuthSession {
  userId: string
  username: string
  roles: readonly RoleCode[]
  token: string
  wardIds?: readonly string[]
  departmentId?: string | null
  workspace?: WorkstationMode | null
}

interface StoredSession {
  userId: string
  username: string
  roles: RoleCode[]
  token: string
  wardIds: string[]
  departmentId: string | null
  workspace: WorkstationMode | null
}

export const useAuthStore = defineStore('auth', () => {
  const restored = readSession()
  const userId = ref<string | null>(restored?.userId ?? null)
  const username = ref<string | null>(restored?.username ?? null)
  const roles = ref<RoleCode[]>(restored?.roles ?? [])
  const token = ref<string | null>(restored?.token ?? null)
  const wardIds = ref<string[]>(restored?.wardIds ?? [])
  const departmentId = ref<string | null>(restored?.departmentId ?? null)
  const workspace = ref<WorkstationMode | null>(restored?.workspace ?? null)

  const isAuthenticated = computed(() => Boolean(token.value))
  const canSignEmr = computed(() => hasRole('ATTENDING') || hasRole('CHIEF'))
  const canApproveOverflowTemporaryBed = computed(() => hasRole('CHIEF'))
  const canManageConfig = computed(() => hasRole('ADMIN'))
  const isOutpatientWorkspace = computed(() => workspace.value === 'OUTPATIENT')
  const isInpatientWorkspace = computed(() => workspace.value === 'INPATIENT')

  function setSession(session: AuthSession) {
    const previousUserId = userId.value
    const previousWorkspace = workspace.value
    const nextWorkspace = session.workspace ?? null
    // 仅切换不同账号或不同工作站时清理旧账号缓存；同账号刷新/重设同一 session 保留 localStorage 长缓存
    const accountChanged = Boolean(
      (previousUserId && previousUserId !== session.userId)
      || (previousWorkspace && previousWorkspace !== nextWorkspace),
    )
    if (accountChanged) {
      getActiveClinicalCache()?.clearAll()
      clearClinicalCacheStorage()
      getActiveAiPrefill()?.clear()
    }
    userId.value = session.userId
    username.value = session.username
    roles.value = [...session.roles]
    token.value = session.token
    wardIds.value = [...(session.wardIds ?? [])]
    departmentId.value = session.departmentId ?? null
    workspace.value = nextWorkspace
    writeSession()
    // 重新登录 / 切换角色 / 切换工作站后清空主动播报去重指纹与旧卡片，确保紧急提醒立即重新弹出
    resetAllProactiveNoticeState()
  }

  function clearSession() {
    getActiveClinicalCache()?.clearAll()
    clearClinicalCacheStorage()
    getActiveAiPrefill()?.clear()
    userId.value = null
    username.value = null
    roles.value = []
    token.value = null
    wardIds.value = []
    departmentId.value = null
    workspace.value = null
    try {
      sessionStorage.removeItem(SESSION_KEY)
    } catch {
      // 存储不可用时只清内存会话。
    }
    // 退出登录清空主动播报去重指纹与共享紧急卡片
    resetAllProactiveNoticeState()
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
      workspace: workspace.value,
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
    workspace,
    isAuthenticated,
    canSignEmr,
    canApproveOverflowTemporaryBed,
    canManageConfig,
    isOutpatientWorkspace,
    isInpatientWorkspace,
    setSession,
    clearSession,
    hasRole,
  }
})

export function homePathFor(
  roles: readonly RoleCode[],
  workspace?: WorkstationMode | null,
): string {
  if (workspace === 'OUTPATIENT') {
    return '/outpatient'
  }
  return roles.includes('ADMIN') ? '/config' : '/'
}

export function loginPathFor(workspace?: WorkstationMode | null): string {
  return workspace === 'OUTPATIENT' ? '/login/outpatient' : '/login'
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
    const workspace: WorkstationMode | null =
      parsed.workspace === 'INPATIENT' || parsed.workspace === 'OUTPATIENT'
        ? parsed.workspace
        : null
    return {
      userId: parsed.userId,
      username: parsed.username,
      roles,
      token: parsed.token,
      wardIds: Array.isArray(parsed.wardIds) ? parsed.wardIds.filter((id) => typeof id === 'string') : [],
      departmentId: typeof parsed.departmentId === 'string' ? parsed.departmentId : null,
      workspace,
    }
  } catch {
    return null
  }
}
