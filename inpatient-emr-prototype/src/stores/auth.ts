import { defineStore } from 'pinia'
import { ref } from 'vue'
import { DEMO_USERS } from '@/mock/inpatientData'
import type { UserProfile, UserRole } from '@/types'

export const useAuthStore = defineStore('auth', () => {
  const user = ref<UserProfile>(DEMO_USERS[0])
  const isAuthenticated = ref(true)

  function loginAsRole(role: UserRole) {
    const matched = DEMO_USERS.find((u) => u.role === role) || DEMO_USERS[0]
    user.value = matched
    isAuthenticated.value = true
  }

  function logout() {
    isAuthenticated.value = false
  }

  return { user, isAuthenticated, loginAsRole, logout }
})
