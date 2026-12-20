import { ref } from 'vue'
import { apiGet } from '@/api/client'

export interface HealthSnapshot {
  service: string
  contractVersion: string
  sampleSnowflakeId: string
  serverTimeUtc: string
}

export function useHealth() {
  const loading = ref(false)
  const errorMessage = ref('')
  const health = ref<HealthSnapshot | null>(null)

  async function load() {
    loading.value = true
    errorMessage.value = ''
    try {
      health.value = await apiGet<HealthSnapshot>('/health')
    } catch (error) {
      health.value = null
      errorMessage.value = error instanceof Error ? error.message : '健康检查失败'
    } finally {
      loading.value = false
    }
  }

  return { loading, errorMessage, health, load }
}
