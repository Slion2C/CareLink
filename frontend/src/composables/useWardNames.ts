import { ref } from 'vue'
import { fetchWards } from '@/api/config'

/** 病区 id → 名称映射，供筛选下拉展示；加载失败时回退显示病区编号。 */
export function useWardNames() {
  const wardNames = ref<Record<string, string>>({})

  function wardLabel(id: string): string {
    if (!id) return '全部病区'
    return wardNames.value[id] || `病区 ${id}`
  }

  async function loadWardNames(): Promise<void> {
    try {
      const wards = await fetchWards()
      wardNames.value = Object.fromEntries(
        wards.map((ward) => [ward.wardId, ward.wardName || ward.wardCode]),
      )
    } catch {
      // 病区名称加载失败时下拉显示病区编号
    }
  }

  return { wardNames, wardLabel, loadWardNames }
}
