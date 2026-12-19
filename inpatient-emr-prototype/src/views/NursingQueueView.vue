<template>
  <div class="nursing-page">
    <!-- AI 护理负荷分析与智能派单建议 -->
    <div class="section-card ai-dispatch-card">
      <div class="section-title">
        <div class="ai-title-wrap">
          <span>AI 护理负荷分析与智能派单</span>
          <span class="badge badge-info">加权负荷模型 · 组长确认后生效</span>
        </div>
        <el-space size="small">
          <el-select v-model="selectedIncomingId" size="small" style="width: 240px">
            <el-option
              v-for="p in incomingQueue"
              :key="p.id"
              :label="`${p.patientName} · ${p.bedCode}床${p.highRisk ? '（高危）' : ''}`"
              :value="p.id"
            />
          </el-select>
        </el-space>
      </div>

      <div class="ai-grid">
        <!-- 左侧：当班护士加权负荷 -->
        <div class="workload-col">
          <div class="sub-label">当班护士加权负荷（按任务耗时 × 风险系数实时计算）</div>
          <div v-for="n in nurseWorkloads" :key="n.name" class="nurse-row">
            <div class="nurse-head">
              <div class="nurse-name-wrap">
                <strong>{{ n.name }}</strong>
                <span class="nurse-meta">{{ n.level }} · {{ n.zone }}</span>
              </div>
              <span class="badge" :class="n.statusClass">{{ n.statusLabel }}</span>
            </div>

            <div class="load-bar-track">
              <div
                class="load-bar-fill"
                :class="`fill-${n.tone}`"
                :style="{ width: `${Math.min(100, Math.round((n.score / 85) * 100))}%` }"
              ></div>
            </div>

            <div class="nurse-stats mono">
              <span>待办 {{ n.activeCount }} 条</span>
              <span>高危 {{ n.highRiskCount }} 条</span>
              <span>预计 {{ n.estMinutes }} min</span>
              <span>已完成 {{ n.doneCount }}</span>
              <strong>负荷分 {{ n.score }}</strong>
            </div>
          </div>
        </div>

        <!-- 右侧：下一患者任务派单建议 -->
        <div class="recommend-col">
          <div class="sub-label">下一个待分配患者 / 任务 AI 推荐</div>
          <div v-if="currentIncoming && recommendedPrimary" class="rec-card">
            <div class="rec-top">
              <div>
                <strong>{{ currentIncoming.bedCode }} · {{ currentIncoming.patientName }}</strong>
                <span class="rec-room mono">{{ currentIncoming.roomNo }}室</span>
              </div>
              <el-space size="small">
                <el-button size="small" text type="primary" @click="locateOnFloorPlan(currentIncoming.bedCode)">
                  在平面图定位
                </el-button>
                <span v-if="currentIncoming.highRisk" class="badge badge-danger">高危 · 需双核</span>
                <span v-else class="badge badge-success">常规护理</span>
              </el-space>
            </div>
            <div class="rec-task">{{ currentIncoming.title }}</div>

            <div class="rec-result">
              <div class="rec-item">
                <span class="rec-label">推荐主责护士</span>
                <strong class="rec-person">{{ recommendedPrimary.name }}</strong>
                <span class="rec-zone">{{ recommendedPrimary.zone }}</span>
              </div>
              <div v-if="currentIncoming.highRisk && recommendedDoubleCheck" class="rec-item">
                <span class="rec-label">推荐双核搭档</span>
                <strong class="rec-person">{{ recommendedDoubleCheck.name }}</strong>
                <span class="rec-zone">已自动排除主责人</span>
              </div>
            </div>

            <ul class="rec-reasons">
              <li v-for="(r, i) in recommendReasons" :key="i">{{ r }}</li>
            </ul>

            <el-button
              type="primary"
              size="small"
              style="width: 100%; margin-top: 10px"
              @click="confirmAiDispatch"
            >
              确认派单给 {{ recommendedPrimary.name }}（实时重算负荷）
            </el-button>
          </div>
          <el-empty v-else description="当前待分配队列已全部派发完毕" :image-size="60" />
        </div>
      </div>
    </div>

    <!-- 原有护理任务闭环列表 -->
    <div class="section-card">
      <div class="section-title">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>护理任务闭环（高危药双人核对 / PDA 核对 / 异常执行分支）</span>
          <el-tag v-if="bedFilter" closable size="small" type="success" @close="clearBedFilter">
            床位筛选：{{ bedFilter }}
          </el-tag>
        </div>
        <el-space size="small">
          <el-select v-model="shift" size="small" style="width: 110px">
            <el-option label="全部班次" value="全部" />
            <el-option label="白班" value="白班" />
            <el-option label="小夜" value="小夜" />
            <el-option label="大夜" value="大夜" />
          </el-select>
          <el-select v-model="status" size="small" style="width: 120px">
            <el-option label="全部状态" value="全部" />
            <el-option label="待执行" value="PENDING" />
            <el-option label="已完成" value="COMPLETED" />
            <el-option label="部分执行" value="PARTIAL" />
            <el-option label="患者拒绝" value="PATIENT_REFUSED" />
            <el-option label="暂缓执行" value="DELAYED" />
          </el-select>
        </el-space>
      </div>
      <div class="section-body" style="padding-top: 8px">
        <table class="proto-table">
          <thead>
            <tr>
              <th>计划时间</th>
              <th>床位 / 患者</th>
              <th>班次</th>
              <th>任务内容与安全标识</th>
              <th>执行人 / 双核</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in filteredTasks" :key="t.id">
              <td class="mono">{{ t.plannedTime }}</td>
              <td>{{ t.bedCode }} · {{ t.patientName }}</td>
              <td>{{ t.shift }}</td>
              <td>
                <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                  <span>{{ t.title }}</span>
                  <span v-if="t.highRisk" class="badge badge-danger">高危·双核</span>
                </div>
                <div v-if="t.resultNote" style="font-size: 11px; color: var(--muted)">{{ t.resultNote }}</div>
              </td>
              <td>
                {{ t.assignee }}
                <div v-if="t.doubleCheckBy" style="font-size: 11px; color: var(--success)">双核：{{ t.doubleCheckBy }}</div>
              </td>
              <td><span class="badge" :class="taskClass(t.status)">{{ taskLabel(t.status) }}</span></td>
              <td>
                <el-space size="small" wrap>
                  <el-button size="small" text type="primary" @click="locateOnFloorPlan(t.bedCode)">
                    定位床位
                  </el-button>
                  <el-button v-if="t.status === 'PENDING' || t.status === 'IN_PROGRESS'" size="small" type="primary" plain @click="openExec(t, 'COMPLETED')">
                    完成
                  </el-button>
                  <el-button v-if="t.status === 'PENDING'" size="small" @click="openExec(t, 'PARTIAL')">异常/暂缓</el-button>
                </el-space>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <el-dialog v-model="execVisible" :title="execTarget?.highRisk ? '高危药品双人核对执行' : '护理任务执行确认'" width="460px">
      <el-form label-width="108px">
        <el-form-item label="模拟 PDA 核对">
          <el-checkbox v-model="pdaChecked">已核对腕带、床头卡及药品批号无误</el-checkbox>
        </el-form-item>
        <el-form-item v-if="execTarget?.highRisk && execStatus === 'COMPLETED'" label="双人核对护士">
          <el-input v-model="doubleCheckBy" placeholder="请输入第二核对护士姓名/工号" />
        </el-form-item>
        <el-form-item label="执行结果">
          <el-radio-group v-model="execStatus">
            <el-radio-button value="COMPLETED">已完成</el-radio-button>
            <el-radio-button value="PARTIAL">部分执行</el-radio-button>
            <el-radio-button value="PATIENT_REFUSED">患者拒绝</el-radio-button>
            <el-radio-button value="DELAYED">暂缓执行</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="观察值 / 原因">
          <el-input v-model="execNote" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="execVisible = false">取消</el-button>
        <el-button type="primary" :disabled="!pdaChecked" @click="submitExec">确认提交</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useInpatientApi } from '@/composables/useInpatient'
import { useNursingQueueStore } from '@/stores/nursingQueue'
import type { NursingTask, NursingTaskStatus } from '@/types'

const api = useInpatientApi()
const store = useNursingQueueStore()
const route = useRoute()
const router = useRouter()
const tasks = ref<NursingTask[]>([])
const shift = ref('全部')
const status = ref('全部')
const bedFilter = ref(typeof route.query.bedCode === 'string' ? route.query.bedCode : '')

watch(
  () => route.query.bedCode,
  (val) => {
    bedFilter.value = typeof val === 'string' ? val : ''
  },
)

function locateOnFloorPlan(bedCode: string) {
  router.push({ path: '/inpatient/beds', query: { bedCode } })
}
function clearBedFilter() {
  bedFilter.value = ''
  if (route.query.bedCode) {
    router.replace({ path: '/inpatient/nursing/tasks' })
  }
}

const execVisible = ref(false)
const execTarget = ref<NursingTask | null>(null)
const execStatus = ref<NursingTaskStatus>('COMPLETED')
const execNote = ref('执行顺利，穿刺部位无渗出，生命体征平稳')
const doubleCheckBy = ref('林晓雯（主管护师）')
const pdaChecked = ref(true)

// 当班护士主数据与责任管床分区（与 CAD 平面图对应）
interface NurseProfile {
  name: string
  level: string
  canHighRisk: boolean
  zone: string
  rooms: string[]
  onDuty: boolean
}
const nurses: NurseProfile[] = [
  { name: '周雨桐', level: '主管护师', canHighRisk: true, zone: 'B区（304–305室）', rooms: ['304', '305'], onDuty: true },
  { name: '林晓雯', level: '主管护师', canHighRisk: true, zone: 'A区（301–302室）', rooms: ['301', '302'], onDuty: true },
  { name: '陈思佳', level: '护师（规培）', canHighRisk: false, zone: 'C区（303隔离/机动）', rooms: ['303'], onDuty: true },
]

// 待分配的新入科患者任务队列
interface IncomingTask {
  id: string
  patientName: string
  bedCode: string
  roomNo: string
  title: string
  shift: string
  plannedTime: string
  highRisk: boolean
}
const incomingQueue = ref<IncomingTask[]>([
  {
    id: 'inc-1',
    patientName: '赵海峰',
    bedCode: '03-02',
    roomNo: '301',
    title: '去甲肾上腺素微量泵维持（入科评估 + 双核）',
    shift: '白班',
    plannedTime: '2026-12-19 15:30',
    highRisk: true,
  },
  {
    id: 'inc-2',
    patientName: '林秀兰',
    bedCode: '03-15',
    roomNo: '305',
    title: '入科护理评估 + 布地奈德雾化吸入',
    shift: '白班',
    plannedTime: '2026-12-19 16:00',
    highRisk: false,
  },
])
const selectedIncomingId = ref('inc-1')
const currentIncoming = computed(
  () => incomingQueue.value.find((p) => p.id === selectedIncomingId.value) || incomingQueue.value[0] || null,
)

function estimateTask(t: Pick<NursingTask, 'title' | 'highRisk'>) {
  if (t.highRisk || /氯化钾|高危|去甲肾上腺素|输血/.test(t.title)) {
    return { minutes: 20, weight: 32 }
  }
  if (/静滴|输液|泵/.test(t.title)) {
    return { minutes: 14, weight: 18 }
  }
  if (/标本|采血|血气/.test(t.title)) {
    return { minutes: 10, weight: 12 }
  }
  return { minutes: 6, weight: 8 }
}

const nurseWorkloads = computed(() =>
  nurses.map((n) => {
    const mine = tasks.value.filter((t) => t.assignee.includes(n.name))
    const active = mine.filter((t) => t.status === 'PENDING' || t.status === 'IN_PROGRESS')
    const doneCount = mine.filter((t) => t.status === 'COMPLETED').length
    const highRiskCount = active.filter((t) => t.highRisk).length
    let estMinutes = 0
    let score = 0
    for (const t of active) {
      const e = estimateTask(t)
      estMinutes += e.minutes
      score += e.weight
    }
    const tone = score >= 55 ? 'danger' : score >= 28 ? 'accent' : 'success'
    const statusLabel = score >= 55 ? '负荷偏高' : score >= 28 ? '负荷均衡' : '可接单'
    const statusClass = score >= 55 ? 'badge-danger' : score >= 28 ? 'badge-accent' : 'badge-success'
    return { ...n, activeCount: active.length, doneCount, highRiskCount, estMinutes, score, tone, statusLabel, statusClass }
  }),
)

const rankedCandidates = computed(() => {
  const inc = currentIncoming.value
  if (!inc) return []
  return nurseWorkloads.value
    .filter((n) => n.onDuty && (!inc.highRisk || n.canHighRisk))
    .map((n) => {
      const sameZone = n.rooms.includes(inc.roomNo)
      // 综合分：负荷越低越好 + 同责任分区动线加分
      const rankScore = 100 - n.score + (sameZone ? 22 : 0)
      return { ...n, sameZone, rankScore }
    })
    .sort((a, b) => b.rankScore - a.rankScore)
})

const recommendedPrimary = computed(() => rankedCandidates.value[0] || null)
const recommendedDoubleCheck = computed(() => {
  const primaryName = recommendedPrimary.value?.name
  return nurseWorkloads.value.find((n) => n.onDuty && n.canHighRisk && n.name !== primaryName) || null
})

const recommendReasons = computed(() => {
  const inc = currentIncoming.value
  const p = recommendedPrimary.value
  if (!inc || !p) return []
  const list = [
    `当前加权负荷分 ${p.score}（预计 ${p.estMinutes} min，${p.statusLabel}）`,
    inc.highRisk ? `硬约束通过：${p.level}，具备高危药品独立执行资质` : `硬约束通过：${p.level}，在岗可承接常规护理`,
  ]
  if (p.sameZone) list.push(`动线最优：${inc.roomNo}室 属于 ${p.zone}，减少跨区折返`)
  else list.push(`跨区平衡：虽非 ${inc.roomNo}室 原责护，但当前同区护士负荷明显偏高`)
  return list
})

function confirmAiDispatch() {
  const inc = currentIncoming.value
  const p = recommendedPrimary.value
  if (!inc || !p) return
  tasks.value.unshift({
    id: `ai-${Date.now()}`,
    plannedTime: inc.plannedTime,
    bedCode: inc.bedCode,
    patientName: inc.patientName,
    shift: inc.shift,
    title: inc.title,
    assignee: p.name,
    doubleCheckBy: inc.highRisk ? recommendedDoubleCheck.value?.name : undefined,
    highRisk: inc.highRisk,
    status: 'PENDING',
    resultNote: `AI 建议派单（负荷分 ${p.score}），已由组长确认`,
  } as NursingTask)
  incomingQueue.value = incomingQueue.value.filter((x) => x.id !== inc.id)
  selectedIncomingId.value = incomingQueue.value[0]?.id || ''
  store.setPendingCount(tasks.value.filter((t) => t.status === 'PENDING').length)
  ElMessage.success(`已将 ${inc.patientName}（${inc.bedCode}）派单给 ${p.name}，负荷已实时重算`)
}

const filteredTasks = computed(() =>
  tasks.value.filter(
    (t) =>
      (shift.value === '全部' || t.shift === shift.value) &&
      (status.value === '全部' || t.status === status.value) &&
      (!bedFilter.value || t.bedCode === bedFilter.value),
  ),
)

function taskLabel(s: NursingTaskStatus) {
  return {
    PENDING: '待执行',
    ASSIGNED: '已派工',
    IN_PROGRESS: '执行中',
    COMPLETED: '已完成',
    PARTIAL: '部分执行',
    PATIENT_REFUSED: '患者拒绝',
    DELAYED: '暂缓执行',
    SKIPPED: '已跳过',
    CANCELLED: '已取消',
  }[s]
}
function taskClass(s: NursingTaskStatus) {
  return {
    PENDING: 'badge-warning',
    ASSIGNED: 'badge-info',
    IN_PROGRESS: 'badge-info',
    COMPLETED: 'badge-success',
    PARTIAL: 'badge-warning',
    PATIENT_REFUSED: 'badge-danger',
    DELAYED: 'badge-neutral',
    SKIPPED: 'badge-neutral',
    CANCELLED: 'badge-neutral',
  }[s]
}

async function load() {
  tasks.value = await api.getNursingTasks()
  store.setPendingCount(tasks.value.filter((t) => t.status === 'PENDING').length)
}

function openExec(t: NursingTask, st: NursingTaskStatus) {
  execTarget.value = t
  execStatus.value = st
  pdaChecked.value = true
  execNote.value = st === 'COMPLETED' ? '执行顺利，生命体征平稳' : '患者外出 CT 检查，待返回后补执行'
  execVisible.value = true
}

async function submitExec() {
  if (!execTarget.value) return
  try {
    await api.updateNursingTask(
      execTarget.value.id,
      execStatus.value,
      execNote.value,
      execTarget.value.highRisk ? doubleCheckBy.value : undefined,
    )
    execVisible.value = false
    await load()
    ElMessage.success('护理执行结果已留痕记录')
  } catch (e: any) {
    ElMessage.error(e.message)
  }
}

onMounted(load)
</script>

<style scoped>
.nursing-page { display: flex; flex-direction: column; gap: 14px; }
.ai-title-wrap { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.ai-grid {
  display: grid;
  grid-template-columns: 1.25fr 1fr;
  gap: 16px;
  padding: 14px 18px 18px;
}
@media (max-width: 960px) {
  .ai-grid { grid-template-columns: 1fr; }
}
.sub-label { font-size: 12px; color: var(--muted); font-weight: 600; margin-bottom: 10px; }

.workload-col { display: flex; flex-direction: column; gap: 10px; }
.nurse-row {
  border: 1px solid var(--border);
  border-radius: 10px;
  padding: 10px 12px;
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
}
.nurse-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; }
.nurse-name-wrap { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; }
.nurse-meta { font-size: 11px; color: var(--muted); }
.load-bar-track { height: 7px; border-radius: 999px; background: var(--border); overflow: hidden; margin-bottom: 6px; }
.load-bar-fill { height: 100%; border-radius: 999px; transition: width 0.25s ease; }
.fill-success { background: var(--success); }
.fill-accent { background: var(--accent); }
.fill-danger { background: var(--danger); }
.nurse-stats { display: flex; flex-wrap: wrap; gap: 10px; font-size: 11px; color: var(--muted); }
.nurse-stats strong { margin-left: auto; color: var(--fg); }

.rec-card {
  border: 1.5px solid color-mix(in oklch, var(--accent) 42%, var(--border));
  border-radius: 12px;
  padding: 12px 14px;
  background: color-mix(in oklch, var(--accent-soft) 55%, var(--surface));
}
.rec-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.rec-room { font-size: 11px; color: var(--muted); margin-left: 6px; }
.rec-task { font-size: 13px; color: var(--fg); margin: 6px 0 10px; font-weight: 500; }
.rec-result { display: flex; flex-direction: column; gap: 6px; padding: 8px 10px; border-radius: 8px; background: var(--surface); border: 1px solid var(--border); }
.rec-item { display: flex; align-items: center; gap: 8px; font-size: 12px; }
.rec-label { color: var(--muted); min-width: 72px; }
.rec-person { color: var(--accent); font-size: 13px; }
.rec-zone { font-size: 11px; color: var(--muted); margin-left: auto; }
.rec-reasons { margin: 8px 0 0; padding-left: 16px; font-size: 11.5px; color: var(--muted); line-height: 1.6; }
</style>
