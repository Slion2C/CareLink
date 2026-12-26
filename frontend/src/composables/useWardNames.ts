import { ref } from 'vue'
import { fetchWards } from '@/api/config'
import { getActiveClinicalCache } from '@/stores/clinicalCache'

/** 病区 id → 名称映射，供筛选下拉展示；名称未加载/加载失败时只显示「病区」，不露编号。 */
export function useWardNames() {
  const wardNames = ref<Record<string, string>>({})

  function wardLabel(id: string): string {
    if (!id) return '全部病区'
    return wardNames.value[id] || '病区'
  }

  async function loadWardNames(): Promise<void> {
    try {
      const cache = getActiveClinicalCache()
      const wards = cache ? await cache.getWards() : await fetchWards()
      wardNames.value = Object.fromEntries(
        wards.map((ward) => [ward.wardId, ward.wardName || ward.wardCode]),
      )
    } catch {
      // 病区名称加载失败时下拉只显示「病区」，不回退编号
    }
  }

  return { wardNames, wardLabel, loadWardNames }
}
