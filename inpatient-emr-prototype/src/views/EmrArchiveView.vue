<template>
  <div class="audit-page">
    <!-- 顶部作用域筛选条：按「住院号 + 文书ID」隔离展示 -->
    <div class="section-card scope-card">
      <div class="scope-row">
        <div class="scope-left">
          <PatientSwitchBar
            v-model="selectedAdmissionNo"
            :patients="patientOptions"
            allow-all
            label="切换患者"
            @change="onAdmissionChange"
          />
          <el-select
            v-model="selectedDocId"
            size="small"
            style="width: 210px"
            clearable
            placeholder="全部文书"
            :disabled="!selectedAdmissionNo"
            @change="onDocFilterChange"
          >
            <el-option label="全部文书" value="" />
            <el-option
              v-for="d in docOptions"
              :key="d.docId"
              :label="`${d.docTitle}（${d.docId}）`"
              :value="d.docId"
            />
          </el-select>
          <span class="badge badge-accent">存储单位：住院号 + 文书ID + 版本号</span>
        </div>
        <div class="scope-stats mono">
          <span>文书 {{ docGroups.length }} 份</span>
          <span>变更 {{ filteredVersions.length }} 条</span>
          <span>调用日志 {{ filteredLogs.length }} 条</span>
          <el-button
            v-if="selectedPatientBedCode"
            size="small"
            plain
            type="primary"
            @click="locateOnFloorPlan(selectedPatientBedCode)"
          >
            定位平面图（{{ selectedPatientBedCode }}）
          </el-button>
          <el-button
            v-else
            size="small"
            @click="router.push('/inpatient/beds')"
          >
            打开 CAD 平面图
          </el-button>
        </div>
      </div>
    </div>

    <!-- 渐进式披露：文书摘要 → 版本时间线 → 单版本差异详情 -->
    <div class="section-card">
      <div class="section-title" style="flex-wrap: wrap; gap: 10px">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>不可变版本历史与三级医师修改留痕（按文书渐进展开）</span>
          <span class="mono" style="font-size: 11px; color: var(--muted)">
            {{ scopeSummary }}
          </span>
        </div>
        <el-space v-if="docGroups.length" size="small">
          <el-button size="small" text type="primary" @click="expandAllDocs">展开全部文书</el-button>
          <el-button size="small" text @click="collapseAllDocs">全部收起</el-button>
        </el-space>
      </div>

      <div class="section-body" style="padding-top: 10px">
        <div v-if="docGroups.length" class="doc-group-list">
          <div
            v-for="group in docGroups"
            :key="group.key"
            class="doc-group-card"
            :class="{ open: expandedDocKeys.has(group.key) }"
          >
            <!-- 第 1 层：同一份病历文书的摘要头（点击展开变更列表） -->
            <button type="button" class="doc-group-header" @click="toggleDocGroup(group.key)">
              <div class="doc-head-left">
                <span class="chevron" :class="{ rotated: expandedDocKeys.has(group.key) }">▸</span>
                <strong>{{ group.docTitle }}</strong>
                <span class="mono doc-id-chip">{{ group.docId }}</span>
                <span v-if="!selectedAdmissionNo" class="doc-patient-chip">
                  {{ group.patientName }} · <span class="mono">{{ group.admissionNo }}</span>
                </span>
                <span v-if="group.bedCode" class="badge badge-neutral mono">
                  {{ group.bedCode }}{{ group.roomNo ? ` · ${group.roomNo}室` : '' }}
                </span>
                <span class="badge badge-info mono">最新 v{{ group.latest.version }}</span>
                <span class="badge" :class="statusBadgeClass(group.latest.status)">
                  {{ group.latest.status }}
                </span>
              </div>
              <div class="doc-head-right">
                <span class="doc-meta-text">共 {{ group.versions.length }} 次变更</span>
                <span class="doc-meta-text">{{ group.latest.updatedBy }}</span>
                <span class="doc-meta-text mono">{{ group.latest.updatedAt }}</span>
                <el-button
                  v-if="group.bedCode"
                  size="small"
                  text
                  type="primary"
                  @click.stop="locateOnFloorPlan(group.bedCode)"
                >
                  定位床位
                </el-button>
                <span class="toggle-hint">
                  {{ expandedDocKeys.has(group.key) ? '收起历史' : '查看变更' }}
                </span>
              </div>
            </button>

            <!-- 第 2 层：展开后显示该文书的每次版本变更（摘要行） -->
            <div v-if="expandedDocKeys.has(group.key)" class="version-timeline">
              <div
                v-for="v in group.versions"
                :key="versionRowKey(v)"
                class="version-item"
                :class="{ open: expandedVersionKeys.has(versionRowKey(v)) }"
              >
                <button type="button" class="version-row" @click="toggleVersion(versionRowKey(v))">
                  <div class="version-row-left">
                    <span class="ver-pill mono">v{{ v.version }}</span>
                    <span class="ver-time mono">{{ v.updatedAt }}</span>
                    <span class="ver-user">
                      {{ v.updatedBy }}
                      <span class="ver-role">（{{ v.roleLabel }}）</span>
                    </span>
                    <span class="badge badge-accent">{{ v.source }}</span>
                    <span class="badge" :class="statusBadgeClass(v.status)">{{ v.status }}</span>
                    <span class="ver-reason">{{ v.changeReason }}</span>
                  </div>
                  <span class="ver-toggle">
                    {{ expandedVersionKeys.has(versionRowKey(v)) ? '收起差异 ▴' : '展开差异 ▾' }}
                  </span>
                </button>

                <!-- 第 3 层：点击单个版本后才展开红删蓝插 Track Changes 与完整哈希 -->
                <div v-if="expandedVersionKeys.has(versionRowKey(v))" class="version-detail">
                  <div class="detail-meta">
                    <span><strong>摘要变化：</strong>{{ v.summaryDiff }}</span>
                    <span class="mono detail-hash">哈希：{{ v.contentHash }}</span>
                  </div>
                  <div v-if="v.diffSegments" class="track-diff">
                    <div class="track-diff-label">三级医师修改留痕（红删蓝插 Track Changes）</div>
                    <div class="track-diff-content">
                      <template v-for="(seg, i) in v.diffSegments" :key="i">
                        <del v-if="seg.type === 'del'" class="diff-del">{{ seg.text }}</del>
                        <ins v-else-if="seg.type === 'add'" class="diff-add">{{ seg.text }}</ins>
                        <span v-else>{{ seg.text }}</span>
                      </template>
                    </div>
                  </div>
                  <div v-else class="detail-no-diff">
                    本版本为初始建档或草稿生成，无行内红删蓝插对比片段。
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>
        <el-empty v-else description="当前筛选范围内暂无版本留痕记录" :image-size="56" />
      </div>
    </div>

    <div class="section-card">
      <div class="section-title">
        <span>Tool Calling 归档工具调用与作废审计日志</span>
        <span class="mono" style="font-size: 11px; color: var(--muted)">
          {{ scopeSummary }}
        </span>
      </div>
      <div class="section-body" style="padding-top: 8px">
        <table v-if="filteredLogs.length" class="proto-table">
          <thead>
            <tr>
              <th>调用时间</th>
              <th v-if="!selectedAdmissionNo">住院号</th>
              <th>工具名</th>
              <th>文书</th>
              <th>确认令牌</th>
              <th>结果</th>
              <th>归档号</th>
              <th>说明</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="log in filteredLogs" :key="log.id">
              <td class="mono">{{ log.calledAt }}</td>
              <td v-if="!selectedAdmissionNo" class="mono">{{ log.admissionNo }}</td>
              <td class="mono">{{ log.toolName }}</td>
              <td>{{ log.docTitle }}</td>
              <td class="mono">{{ log.confirmToken }}</td>
              <td>
                <span class="badge" :class="log.status === 'SUCCEEDED' ? 'badge-success' : log.status === 'SUPERSEDED' ? 'badge-neutral' : 'badge-danger'">
                  {{ log.status }}
                </span>
              </td>
              <td class="mono">{{ log.archiveNo || '-' }}</td>
              <td>{{ log.message }}</td>
            </tr>
          </tbody>
        </table>
        <el-empty v-else description="当前筛选范围内暂无工具调用审计日志" :image-size="56" />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import PatientSwitchBar, { type SwitchablePatient } from '@/components/PatientSwitchBar.vue'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import type { AdmissionRecord, BedInfo, EmrVersionItem, ToolCallLog } from '@/types'

const api = useInpatientApi()
const ctx = useInpatientContextStore()
const route = useRoute()
const router = useRouter()

const versions = ref<EmrVersionItem[]>([])
const logs = ref<ToolCallLog[]>([])
const admissions = ref<AdmissionRecord[]>([])
const floorBeds = ref<BedInfo[]>([])

const selectedAdmissionNo = ref('')
const selectedDocId = ref('')

const expandedDocKeys = ref<Set<string>>(new Set())
const expandedVersionKeys = ref<Set<string>>(new Set())

interface DocVersionGroup {
  key: string
  admissionNo: string
  patientName: string
  bedCode: string
  roomNo: string
  docId: string
  docTitle: string
  versions: EmrVersionItem[]
  latest: EmrVersionItem
}

const patientNameMap = computed(() => {
  const map = new Map<string, string>()
  for (const a of admissions.value) {
    if (a.admissionNo) map.set(a.admissionNo, a.patientName)
  }
  return map
})

const bedByAdmissionMap = computed(() => {
  const map = new Map<string, { bedCode: string; roomNo: string }>()
  for (const b of floorBeds.value) {
    if (b.admissionNo) {
      map.set(b.admissionNo, { bedCode: b.bedCode, roomNo: b.roomNo })
    }
  }
  for (const a of admissions.value) {
    if (a.admissionNo && a.bedCode && !map.has(a.admissionNo)) {
      map.set(a.admissionNo, { bedCode: a.bedCode, roomNo: '' })
    }
  }
  return map
})

const selectedPatientBedCode = computed(() => {
  if (!selectedAdmissionNo.value) return ''
  return bedByAdmissionMap.value.get(selectedAdmissionNo.value)?.bedCode || ''
})

const patientOptions = computed<SwitchablePatient[]>(() => {
  const seen = new Set<string>()
  const list: SwitchablePatient[] = []
  for (const a of admissions.value) {
    if (a.admissionNo && !seen.has(a.admissionNo)) {
      seen.add(a.admissionNo)
      list.push({
        admissionNo: a.admissionNo,
        patientName: a.patientName,
        bedCode: bedByAdmissionMap.value.get(a.admissionNo)?.bedCode || a.bedCode,
        gender: a.gender,
        age: a.age,
        severity: a.severity,
        diagnosis: a.diagnosis,
        allergies: a.allergies,
      })
    }
  }
  for (const v of versions.value) {
    if (!seen.has(v.admissionNo)) {
      seen.add(v.admissionNo)
      list.push({ admissionNo: v.admissionNo, patientName: '在院患者' })
    }
  }
  return list
})

const docOptions = computed(() => {
  if (!selectedAdmissionNo.value) return []
  const map = new Map<string, string>()
  for (const v of versions.value) {
    if (v.admissionNo === selectedAdmissionNo.value) {
      map.set(v.docId, v.docTitle)
    }
  }
  for (const l of logs.value) {
    if (l.admissionNo === selectedAdmissionNo.value && l.docId && !map.has(l.docId)) {
      map.set(l.docId, l.docTitle)
    }
  }
  return Array.from(map.entries()).map(([docId, docTitle]) => ({ docId, docTitle }))
})

const filteredVersions = computed(() =>
  versions.value.filter((v) => {
    if (selectedAdmissionNo.value && v.admissionNo !== selectedAdmissionNo.value) return false
    if (selectedDocId.value && v.docId !== selectedDocId.value) return false
    return true
  }),
)

const docGroups = computed<DocVersionGroup[]>(() => {
  const map = new Map<string, EmrVersionItem[]>()
  for (const v of filteredVersions.value) {
    const key = `${v.admissionNo}::${v.docId}`
    const list = map.get(key) || []
    list.push(v)
    map.set(key, list)
  }
  return Array.from(map.entries()).map(([key, list]) => {
    const sorted = [...list].sort((a, b) => b.version - a.version)
    const latest = sorted[0]
    const bedInfo = bedByAdmissionMap.value.get(latest.admissionNo)
    return {
      key,
      admissionNo: latest.admissionNo,
      patientName: patientNameMap.value.get(latest.admissionNo) || '在院患者',
      bedCode: bedInfo?.bedCode || '',
      roomNo: bedInfo?.roomNo || '',
      docId: latest.docId,
      docTitle: latest.docTitle,
      versions: sorted,
      latest,
    }
  })
})

const filteredLogs = computed(() =>
  logs.value.filter((l) => {
    if (selectedAdmissionNo.value && l.admissionNo !== selectedAdmissionNo.value) return false
    if (selectedDocId.value && l.docId && l.docId !== selectedDocId.value) return false
    return true
  }),
)

const scopeSummary = computed(() => {
  if (!selectedAdmissionNo.value) return '全部患者 · 全部文书'
  if (!selectedDocId.value) return `${selectedAdmissionNo.value} · 全部文书`
  return `${selectedAdmissionNo.value} · ${selectedDocId.value}`
})

function statusBadgeClass(status: EmrVersionItem['status']) {
  if (status === 'SUPERSEDED') return 'badge-neutral'
  if (status === 'SIGNED' || status === 'ARCHIVED') return 'badge-success'
  return 'badge-info'
}

function versionRowKey(v: EmrVersionItem) {
  return `${v.admissionNo}::${v.docId}::v${v.version}`
}

function locateOnFloorPlan(bedCode: string) {
  router.push({ path: '/inpatient/beds', query: { bedCode } })
}

function toggleDocGroup(key: string) {
  const next = new Set(expandedDocKeys.value)
  if (next.has(key)) {
    next.delete(key)
  } else {
    next.add(key)
  }
  expandedDocKeys.value = next
}

function toggleVersion(key: string) {
  const next = new Set(expandedVersionKeys.value)
  if (next.has(key)) {
    next.delete(key)
  } else {
    next.add(key)
  }
  expandedVersionKeys.value = next
}

function expandAllDocs() {
  expandedDocKeys.value = new Set(docGroups.value.map((g) => g.key))
}

function collapseAllDocs() {
  expandedDocKeys.value = new Set()
  expandedVersionKeys.value = new Set()
}

function onAdmissionChange() {
  selectedDocId.value = ''
  expandedDocKeys.value = new Set()
  expandedVersionKeys.value = new Set()
}

function onDocFilterChange() {
  if (selectedAdmissionNo.value && selectedDocId.value) {
    expandedDocKeys.value = new Set([`${selectedAdmissionNo.value}::${selectedDocId.value}`])
  } else {
    expandedDocKeys.value = new Set()
  }
  expandedVersionKeys.value = new Set()
}

watch(
  () => ctx.admissionNo,
  (nextAdm) => {
    if (nextAdm && patientOptions.value.some((p) => p.admissionNo === nextAdm)) {
      selectedAdmissionNo.value = nextAdm
      selectedDocId.value = ''
      expandedDocKeys.value = new Set()
      expandedVersionKeys.value = new Set()
    }
  },
)

onMounted(async () => {
  const [v, l, admList, beds] = await Promise.all([
    api.getEmrVersions(),
    api.getToolLogs(),
    api.getAdmissions(),
    api.getBeds(),
  ])
  versions.value = v
  logs.value = l
  admissions.value = admList

  // 合并 3F / 4F 实时平面图缓存，保证床位号与房号与 CAD 平面图一致
  const mergedBeds: BedInfo[] = []
  const seenBedIds = new Set<string>()
  for (const key of ['cloudbrain:floorplan:v1:3F', 'cloudbrain:floorplan:v1:4F']) {
    try {
      const raw = localStorage.getItem(key)
      if (!raw) continue
      const parsed = JSON.parse(raw)
      if (Array.isArray(parsed?.beds)) {
        for (const b of parsed.beds as BedInfo[]) {
          if (!seenBedIds.has(b.id)) {
            seenBedIds.add(b.id)
            mergedBeds.push(b)
          }
        }
      }
    } catch {
      // 忽略异常
    }
  }
  floorBeds.value = mergedBeds.length ? mergedBeds : beds

  // 支持从 CAD 平面图带 ?bedCode= 或 ?from=bed 跳转过来时自动选中并展开该患者文书
  const qBed = typeof route.query.bedCode === 'string' ? route.query.bedCode : ''
  const qAdm = typeof route.params.admissionNo === 'string' ? route.params.admissionNo : ''
  let targetAdm = ''
  if (qBed) {
    const matchedBed = floorBeds.value.find((b) => b.bedCode === qBed)
    if (matchedBed?.admissionNo) targetAdm = matchedBed.admissionNo
  } else if (qAdm && route.query.from === 'bed') {
    targetAdm = qAdm
  }

  if (targetAdm && patientOptions.value.some((p) => p.admissionNo === targetAdm)) {
    selectedAdmissionNo.value = targetAdm
    expandedDocKeys.value = new Set(docGroups.value.map((g) => g.key))
  } else if (ctx.admissionNo && patientOptions.value.some((p) => p.admissionNo === ctx.admissionNo)) {
    selectedAdmissionNo.value = ctx.admissionNo
  }
})
</script>

<style scoped>
.audit-page { display: flex; flex-direction: column; gap: 14px; }
.scope-card { padding: 10px 16px; }
.scope-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.scope-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.scope-stats {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12px;
  color: var(--muted);
}

.doc-group-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.doc-group-card {
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface);
  overflow: hidden;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}
.doc-group-card.open {
  border-color: color-mix(in oklch, var(--accent) 45%, var(--border));
  box-shadow: var(--shadow-sm);
}
.doc-group-header {
  width: 100%;
  border: none;
  background: var(--surface);
  padding: 12px 14px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  cursor: pointer;
  text-align: left;
  color: var(--fg);
  transition: background 0.15s ease;
}
.doc-group-header:hover {
  background: color-mix(in oklch, var(--accent-soft) 30%, var(--surface));
}
.doc-head-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.doc-head-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}
.chevron {
  display: inline-block;
  font-size: 13px;
  color: var(--muted);
  transition: transform 0.16s ease;
}
.chevron.rotated {
  transform: rotate(90deg);
  color: var(--accent);
}
.doc-id-chip {
  font-size: 11px;
  color: var(--muted);
  background: var(--bg);
  border: 1px solid var(--border);
  padding: 1px 6px;
  border-radius: 4px;
}
.doc-patient-chip {
  font-size: 12px;
  color: var(--muted);
}
.doc-meta-text {
  font-size: 12px;
  color: var(--muted);
}
.toggle-hint {
  font-size: 12px;
  color: var(--accent);
  font-weight: 500;
}

.version-timeline {
  border-top: 1px solid var(--border);
  background: var(--bg);
  padding: 10px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.version-item {
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  overflow: hidden;
}
.version-item.open {
  border-color: color-mix(in oklch, var(--accent) 40%, var(--border));
}
.version-row {
  width: 100%;
  border: none;
  background: transparent;
  padding: 9px 12px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  cursor: pointer;
  text-align: left;
  color: var(--fg);
}
.version-row:hover {
  background: color-mix(in oklch, var(--accent-soft) 24%, var(--surface));
}
.version-row-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}
.ver-pill {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--accent-text);
  background: var(--accent-soft);
  padding: 2px 7px;
  border-radius: 999px;
}
.ver-time {
  font-size: 11.5px;
  color: var(--muted);
}
.ver-user {
  font-size: 12.5px;
  font-weight: 500;
}
.ver-role {
  font-size: 11px;
  color: var(--muted);
  font-weight: 400;
}
.ver-reason {
  font-size: 12.5px;
  color: var(--fg);
}
.ver-toggle {
  font-size: 11.5px;
  color: var(--accent);
  white-space: nowrap;
}

.version-detail {
  border-top: 1px dashed var(--border);
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 12.5px;
}
.detail-meta {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  color: var(--fg);
}
.detail-hash {
  font-size: 11.5px;
  color: var(--muted);
}
.detail-no-diff {
  font-size: 12px;
  color: var(--muted);
}
.track-diff {
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--surface);
  font-size: 12.5px;
  line-height: 1.6;
}
.track-diff-label {
  font-size: 11px;
  color: var(--muted);
  margin-bottom: 4px;
}
.diff-del { color: var(--danger); text-decoration: line-through; background: var(--danger-soft); padding: 0 3px; border-radius: 3px; }
.diff-add { color: var(--accent); text-decoration: underline; background: var(--accent-soft); padding: 0 3px; border-radius: 3px; }
</style>
