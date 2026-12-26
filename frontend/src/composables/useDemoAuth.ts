import { ref } from 'vue'
import { issueDemoToken, type DemoToken } from '../api/demoAuth'
import type { RoleCode, WorkstationMode } from '../types/api'
import { toUserErrorMessage } from '../utils/userErrorMessage'

export function useDemoAuth() {
  const loading = ref(false)
  const errorMessage = ref('')

  async function loginAs(role: RoleCode, workstation?: WorkstationMode): Promise<DemoToken> {
    loading.value = true
    errorMessage.value = ''
    try {
      return await issueDemoToken(role, workstation)
    } catch (error) {
      errorMessage.value = toUserErrorMessage(error, '登录失败，请确认本地服务已启动')
      throw error
    } finally {
      loading.value = false
    }
  }

  return { loading, errorMessage, loginAs }
}
