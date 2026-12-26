import { ref, type Ref } from 'vue'
import { defineStore, getActivePinia } from 'pinia'
import * as configApi from '@/api/config'
import type { CareLevel, ClinicalPathway, EmrTemplate, RoomType, Ward } from '@/api/config'
import * as emrApi from '@/api/emr'
import * as examApi from '@/api/outpatientExam'
import type { ExamCatalogItem, ExamCatalogPage, ExamCatalogQuery } from '@/api/outpatientExam'

export const CLINICAL_CACHE_PREFIX = 'carelink.clinicalCache.v1.'
export const CLINICAL_CACHE_TTL_MS = 600_000
export const EXAM_CATALOG_TTL_MS = 300_000
export const MAX_EXAM_CATALOG_KEYS = 20
const SESSION_STORAGE_KEY = 'carelink.inpatient.session'
const TEMPLATE_KEY_PREFIX = 'emrTemplates:'

interface CacheEntry {
  data: unknown
  expiresAt: number
}

type CacheBucket = Record<string, CacheEntry>

interface ClinicalCacheScope {
  userId: string
  workspace: string
}

function readScope(): ClinicalCacheScope {
  let userId = 'anon'
  let workspace = 'shared'
  try {
    if (typeof sessionStorage !== 'undefined') {
      const raw = sessionStorage.getItem(SESSION_STORAGE_KEY)
      if (raw) {
        const parsed = JSON.parse(raw) as { userId?: unknown; workspace?: unknown }
        if (typeof parsed.userId === 'string' && parsed.userId) userId = parsed.userId
        if (parsed.workspace === 'INPATIENT' || parsed.workspace === 'OUTPATIENT') {
          workspace = parsed.workspace
        }
      }
    }
  } catch {
    // 存储不可用时使用匿名作用域
  }
  return { userId, workspace }
}

function currentStorageKey(): string {
  const scope = readScope()
  return `${CLINICAL_CACHE_PREFIX}${scope.userId}.${scope.workspace}`
}

export function clearClinicalCacheStorage(): void {
  const keys = new Set<string>()
  try {
    keys.add(currentStorageKey())
    if (typeof localStorage !== 'undefined') {
      const storage = localStorage as Storage & { key?: (index: number) => string | null; length?: number }
      if (typeof storage.length === 'number' && typeof storage.key === 'function') {
        for (let index = 0; index < storage.length; index += 1) {
          const key = storage.key(index)
          if (key && key.startsWith(CLINICAL_CACHE_PREFIX)) {
            keys.add(key)
          }
        }
      }
    }
  } catch {
    // ignore
  }
  for (const key of keys) {
    try {
      if (typeof localStorage !== 'undefined') {
        localStorage.removeItem(key)
      }
    } catch {
      // ignore
    }
  }
}

function readBucket(): CacheBucket {
  try {
    if (typeof localStorage === 'undefined') return {}
    const raw = localStorage.getItem(currentStorageKey())
    if (!raw) return {}
    const parsed = JSON.parse(raw) as unknown
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed as CacheBucket : {}
  } catch {
    return {}
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value)
}

function isNonEmptyRecord(value: unknown): value is Record<string, unknown> {
  return isRecord(value) && Object.keys(value).length > 0
}

function isCacheEntry(value: unknown): value is CacheEntry {
  return isRecord(value) && typeof value.expiresAt === 'number' && Number.isFinite(value.expiresAt)
}

function isCacheItemList(value: unknown): value is Record<string, unknown>[] {
  return Array.isArray(value) && value.every((item) => isNonEmptyRecord(item))
}

function examQueryKey(query?: ExamCatalogQuery): string {
  const entries = Object.entries(query ?? {})
    .filter(([, value]) => value !== undefined)
    .sort(([left], [right]) => left.localeCompare(right))
  if (!entries.length) return 'default'
  return entries
    .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(String(value))}`)
    .join('&')
}

export const useClinicalCacheStore = defineStore('clinicalCache', () => {
  const wards = ref<Ward[]>([])
  const roomTypes = ref<RoomType[]>([])
  const careLevels = ref<CareLevel[]>([])
  const emrTemplates = ref<EmrTemplate[]>([])
  const clinicalPathways = ref<ClinicalPathway[]>([])
  const examCatalogMap = ref<Record<string, { items: ExamCatalogItem[]; total: number; fetchedAt: number }>>({})

  const expires = new Map<string, number>()
  const templateCache = new Map<string, EmrTemplate[]>()
  const inflight = new Map<string, Promise<unknown>>()
  const requestSeq = new Map<string, number>()
  let generation = 0

  function persist(): void {
    try {
      if (typeof localStorage === 'undefined') return
      const now = Date.now()
      const bucket: CacheBucket = {}
      for (const [key, expiresAt] of expires) {
        if (!(expiresAt > now)) continue
        let data: unknown
        if (key === 'wards') data = wards.value
        else if (key === 'roomTypes') data = roomTypes.value
        else if (key === 'careLevels') data = careLevels.value
        else if (key === 'emrTemplates') data = emrTemplates.value
        else if (key === 'clinicalPathways') data = clinicalPathways.value
        else if (key.startsWith(TEMPLATE_KEY_PREFIX)) data = templateCache.get(key.slice(TEMPLATE_KEY_PREFIX.length))
        if (data !== undefined) {
          bucket[key] = { data, expiresAt }
        }
      }
      const storageKey = currentStorageKey()
      if (Object.keys(bucket).length === 0) {
        localStorage.removeItem(storageKey)
      } else {
        localStorage.setItem(storageKey, JSON.stringify(bucket))
      }
    } catch {
      // 存储不可用时仅保留内存缓存
    }
  }

  function hydrate(): void {
    const bucket = readBucket()
    const now = Date.now()
    let dirty = false
    const restoreList = <T,>(key: string, target: Ref<T[]>): void => {
      const rawEntry = bucket[key]
      if (rawEntry === undefined) return
      if (!isCacheEntry(rawEntry) || rawEntry.expiresAt <= now || !isCacheItemList(rawEntry.data)) {
        dirty = true
        return
      }
      target.value = rawEntry.data as unknown as T[]
      expires.set(key, rawEntry.expiresAt)
    }
    restoreList('wards', wards)
    restoreList('roomTypes', roomTypes)
    restoreList('careLevels', careLevels)
    restoreList('emrTemplates', emrTemplates)
    restoreList('clinicalPathways', clinicalPathways)
    for (const [key, rawEntry] of Object.entries(bucket)) {
      if (!key.startsWith(TEMPLATE_KEY_PREFIX)) continue
      if (!isCacheEntry(rawEntry) || rawEntry.expiresAt <= now || !isCacheItemList(rawEntry.data)) {
        dirty = true
        continue
      }
      const recordType = key.slice(TEMPLATE_KEY_PREFIX.length)
      templateCache.set(recordType, rawEntry.data as unknown as EmrTemplate[])
      expires.set(key, rawEntry.expiresAt)
    }
    // 检查目录含实时仪器可开状态，不再从本地持久化恢复；旧版本残留键一并清理。
    if (bucket.examCatalog !== undefined) {
      dirty = true
    }
    if (dirty) {
      persist()
    }
  }

  async function loadList<T>(
    key: string,
    target: Ref<T[]>,
    ttl: number,
    fetcher: () => Promise<T[]>,
    force: boolean,
  ): Promise<T[]> {
    if (!force && (expires.get(key) ?? 0) > Date.now()) {
      return target.value
    }
    if (!force) {
      const pending = inflight.get(key)
      if (pending) return pending as Promise<T[]>
    }
    const seq = (requestSeq.get(key) ?? 0) + 1
    requestSeq.set(key, seq)
    const loadGeneration = generation
    const promise = (async () => {
      const data = await fetcher()
      if (loadGeneration === generation && requestSeq.get(key) === seq) {
        target.value = Array.isArray(data) ? data : []
        expires.set(key, Date.now() + ttl)
        persist()
      }
      return data
    })()
    inflight.set(key, promise)
    try {
      return await promise
    } finally {
      if (inflight.get(key) === promise) {
        inflight.delete(key)
      }
    }
  }

  function getWards(options?: { force?: boolean }): Promise<Ward[]> {
    return loadList('wards', wards, CLINICAL_CACHE_TTL_MS, () => configApi.fetchWards(), options?.force ?? false)
  }

  function getRoomTypes(options?: { force?: boolean }): Promise<RoomType[]> {
    return loadList('roomTypes', roomTypes, CLINICAL_CACHE_TTL_MS, () => configApi.fetchRoomTypes(), options?.force ?? false)
  }

  function getCareLevels(options?: { force?: boolean }): Promise<CareLevel[]> {
    return loadList('careLevels', careLevels, CLINICAL_CACHE_TTL_MS, () => configApi.fetchCareLevels(), options?.force ?? false)
  }

  function getClinicalPathways(options?: { force?: boolean }): Promise<ClinicalPathway[]> {
    return loadList('clinicalPathways', clinicalPathways, CLINICAL_CACHE_TTL_MS,
      () => configApi.fetchClinicalPathways(), options?.force ?? false)
  }

  async function getEmrTemplates(options?: { recordType?: string; force?: boolean }): Promise<EmrTemplate[]> {
    const recordType = options?.recordType?.trim()
    const force = options?.force ?? false
    if (!recordType) {
      return loadList('emrTemplates', emrTemplates, CLINICAL_CACHE_TTL_MS,
        () => emrApi.fetchEmrTemplates(), force)
    }
    const key = `${TEMPLATE_KEY_PREFIX}${recordType}`
    const cached = templateCache.get(recordType)
    if (!force && cached && (expires.get(key) ?? 0) > Date.now()) {
      return cached
    }
    if (!force) {
      const pending = inflight.get(key)
      if (pending) return pending as Promise<EmrTemplate[]>
    }
    const seq = (requestSeq.get(key) ?? 0) + 1
    requestSeq.set(key, seq)
    const loadGeneration = generation
    const promise = (async () => {
      const data = await emrApi.fetchEmrTemplates(recordType)
      if (loadGeneration === generation && requestSeq.get(key) === seq) {
        const list = Array.isArray(data) ? data : []
        templateCache.set(recordType, list)
        expires.set(key, Date.now() + CLINICAL_CACHE_TTL_MS)
        persist()
      }
      return data
    })()
    inflight.set(key, promise)
    try {
      return await promise
    } finally {
      if (inflight.get(key) === promise) {
        inflight.delete(key)
      }
    }
  }

  async function getExamCatalogPage(
    query?: ExamCatalogQuery,
    options?: { force?: boolean },
  ): Promise<ExamCatalogPage> {
    const force = options?.force ?? true
    const normalizedKey = examQueryKey(query)
    const cacheKey = `examCatalog:${normalizedKey}`
    if (!force) {
      const cached = examCatalogMap.value[normalizedKey]
      if (cached && cached.fetchedAt + EXAM_CATALOG_TTL_MS > Date.now()) {
        return {
          items: cached.items,
          page: query?.page ?? 1,
          size: query?.size ?? cached.items.length,
          total: cached.total,
        }
      }
    }
    const pending = inflight.get(cacheKey)
    if (pending) return pending as Promise<ExamCatalogPage>
    const seq = (requestSeq.get(cacheKey) ?? 0) + 1
    requestSeq.set(cacheKey, seq)
    const loadGeneration = generation
    const promise = (async () => {
      const page = await examApi.fetchExamCatalog(query ?? {})
      const items = Array.isArray(page?.items) ? page.items : []
      const total = typeof page?.total === 'number' && Number.isFinite(page.total) ? page.total : items.length
      const normalized: ExamCatalogPage = {
        items,
        page: typeof page?.page === 'number' ? page.page : query?.page ?? 1,
        size: typeof page?.size === 'number' ? page.size : query?.size ?? items.length,
        total,
      }
      if (loadGeneration === generation && requestSeq.get(cacheKey) === seq) {
        const fetchedAt = Date.now()
        const nextEntries = Object.entries({
          ...examCatalogMap.value,
          [normalizedKey]: { items, total, fetchedAt },
        }).filter(([, entry]) => entry.fetchedAt + EXAM_CATALOG_TTL_MS > fetchedAt)
          .sort((left, right) => left[1].fetchedAt - right[1].fetchedAt)
        while (nextEntries.length > MAX_EXAM_CATALOG_KEYS) {
          nextEntries.shift()
        }
        examCatalogMap.value = Object.fromEntries(nextEntries)
      }
      return normalized
    })()
    inflight.set(cacheKey, promise)
    try {
      return await promise
    } finally {
      if (inflight.get(cacheKey) === promise) {
        inflight.delete(cacheKey)
      }
    }
  }

  async function getExamCatalog(query?: ExamCatalogQuery, options?: { force?: boolean }): Promise<ExamCatalogItem[]> {
    const page = await getExamCatalogPage(query, options)
    return page.items
  }

  function invalidate(key?: 'wards' | 'roomTypes' | 'careLevels' | 'emrTemplates' | 'clinicalPathways' | 'examCatalog'): void {
    if (!key) {
      clearAll()
      return
    }
    generation += 1
    inflight.clear()
    if (key === 'wards') {
      wards.value = []
      expires.delete('wards')
    } else if (key === 'roomTypes') {
      roomTypes.value = []
      expires.delete('roomTypes')
    } else if (key === 'careLevels') {
      careLevels.value = []
      expires.delete('careLevels')
    } else if (key === 'clinicalPathways') {
      clinicalPathways.value = []
      expires.delete('clinicalPathways')
    } else if (key === 'emrTemplates') {
      emrTemplates.value = []
      templateCache.clear()
      for (const cachedKey of Array.from(expires.keys())) {
        if (cachedKey === 'emrTemplates' || cachedKey.startsWith(TEMPLATE_KEY_PREFIX)) {
          expires.delete(cachedKey)
        }
      }
    } else if (key === 'examCatalog') {
      examCatalogMap.value = {}
      expires.delete('examCatalog')
    }
    persist()
  }

  function clearAll(options?: { clearStorage?: boolean }): void {
    generation += 1
    inflight.clear()
    requestSeq.clear()
    wards.value = []
    roomTypes.value = []
    careLevels.value = []
    emrTemplates.value = []
    clinicalPathways.value = []
    examCatalogMap.value = {}
    expires.clear()
    templateCache.clear()
    if (options?.clearStorage !== false) {
      try {
        if (typeof localStorage !== 'undefined') {
          localStorage.removeItem(currentStorageKey())
        }
      } catch {
        // ignore
      }
    }
  }

  hydrate()

  return {
    wards,
    roomTypes,
    careLevels,
    emrTemplates,
    clinicalPathways,
    examCatalogMap,
    getWards,
    getRoomTypes,
    getCareLevels,
    getEmrTemplates,
    getClinicalPathways,
    getExamCatalog,
    getExamCatalogPage,
    invalidate,
    clearAll,
  }
})

export function getActiveClinicalCache(): ReturnType<typeof useClinicalCacheStore> | null {
  try {
    const pinia = getActivePinia()
    if (!pinia) return null
    return useClinicalCacheStore(pinia)
  } catch {
    return null
  }
}

