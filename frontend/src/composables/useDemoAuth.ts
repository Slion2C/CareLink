import { ref } from 'vue'
import { ApiError } from '../api/client'
import { issueDemoToken, type DemoToken } from '../api/demoAuth'
import type { RoleCode, WorkstationMode } from '../types/api'

export function useDemoAuth() {
  const loading = ref(false)
  const errorMessage = ref('')

  async function loginAs(role: RoleCode, workstation?: WorkstationMode): Promise<DemoToken> {
    loading.value = true
    errorMessage.value = ''
    try {
      return await issueDemoToken(role, workstation)
    } catch (error) {
      errorMessage.value = error instanceof ApiError && error.message
        ? error.message
        : '演示登录失败，请确认本地已开启演示签发'
      throw error
    } finally {
      loading.value = false
    }
  }

  return { loading, errorMessage, loginAs }
}
