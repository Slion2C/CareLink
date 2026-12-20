import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import type { RoleCode } from '../types/api'

export interface AuthSession {
  userId: string
  username: string
  roles: readonly RoleCode[]
  token: string
}

export const useAuthStore = defineStore('auth', () => {
  const userId = ref<string | null>(null)
  const username = ref<string | null>(null)
  const roles = ref<RoleCode[]>([])
  const token = ref<string | null>(null)

  const canSignEmr = computed(() => hasRole('ATTENDING') || hasRole('CHIEF'))
  const canApproveOverflowTemporaryBed = computed(() => hasRole('CHIEF'))
  const canManageConfig = computed(() => hasRole('ADMIN'))

  function setSession(session: AuthSession) {
    userId.value = session.userId
    username.value = session.username
    roles.value = [...session.roles]
    token.value = session.token
  }

  function clearSession() {
    userId.value = null
    username.value = null
    roles.value = []
    token.value = null
  }

  function hasRole(role: RoleCode) {
    return roles.value.includes(role)
  }

  return {
    userId,
    username,
    roles,
    token,
    canSignEmr,
    canApproveOverflowTemporaryBed,
    canManageConfig,
    setSession,
    clearSession,
  }
})
