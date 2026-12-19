import { defineStore } from 'pinia'
import { computed } from 'vue'
import { useAuthStore } from './auth'

export const usePermissionStore = defineStore('permission', () => {
  const auth = useAuthStore()
  const permissions = computed(() => auth.user.permissions)

  function can(perm: string): boolean {
    return permissions.value.includes(perm)
  }

  return { permissions, can }
})
