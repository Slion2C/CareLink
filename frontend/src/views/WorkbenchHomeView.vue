<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { fetchApplications } from '@/api/admissions'
import { listCriticalValues } from '@/api/clinicalSafety'
import { ElMessage } from 'element-plus'
import AppShell from '@/components/AppShell.vue'
import WorkbenchDashboard from '@/components/WorkbenchDashboard.vue'
import { useAuthStore } from '@/stores/auth'
import { useRolePermissions } from '@/composables/useRolePermissions'
import { useWorkbench } from '@/composables/useWorkbench'
import type { DoctorCandidate, Encounter } from '@/api/encounters'
import { emptyWriteKey, resetWriteKey, stableWriteKey } from '@/utils/stableWriteKey'

const auth = useAuthStore()
const router = useRouter()
const pendingAdmissions = ref(0)
const criticalAlerts = ref(0)
const workbench = useWorkbench()
const {
  canAdmit,
  canTransferOrReissue,
  canRecommendDoctor,
  canAssignDoctor,
  canAcceptDoctor,
} = useRolePermissions()
const drawerOpen = ref(false)
const attendingDoctorId = ref('')
const residentDoctorId = ref('')
const careLevelId = ref('')
const transferBedId = ref('')
const transferReason = ref('')
const reissueReason = ref('')
const assignDoctorId = ref('')
const assignRole = ref('ATTENDING')
const specialtyCode = ref('')
const includeWorkload = ref(true)
const admitKey = reactive(emptyWriteKey())
const transferKey = reactive(emptyWriteKey())
const reissueKey = reactive(emptyWriteKey())
const recommendKey = reactive(emptyWriteKey())
const assignKey = reactive(emptyWriteKey())
const acceptKey = reactive(emptyWriteKey())

const todos = computed(() => [
  { label: '待接收的入院申请', count: pendingAdmissions.value, path: '/admissions', level: 'warning' },
  { label: '未签收危急值', count: criticalAlerts.value, path: '/handover', level: 'danger' },
  { label: '预住院待正式入院', count: workbench.preAdmissionCount.value, path: '/admissions', level: 'info' },
  { label: '待接收住院记录', count: workbench.pendingAcceptCount.value, path: '/', level: 'info' },
])

async function loadTodos() {
  try {
    const submitted = await fetchApplications({ status: 'SUBMITTED', page: 1, size: 1 })
    pendingAdmissions.value = submitted.total
  } catch { pendingAdmissions.value = 0 }
  const wardId = workbench.encounters.value[0]?.wardId
  if (wardId) {
    try {
      const alerts = await listCriticalValues(String(wardId), { status: 'PENDING' })
      criticalAlerts.value = alerts.length
    } catch { criticalAlerts.value = 0 }
  }
}

onMounted(async () => {
  try {
    await workbench.loadOverview()
    await loadTodos()
  } catch {
    ElMessage.error(workbench.errorMessage.value || '工作台加载失败')
  }
})

async function openRow(row: Encounter) {
  try {
    await workbench.openEncounter(row.encounterId)
    attendingDoctorId.value = row.attendingDoctorId || ''
    residentDoctorId.value = row.residentDoctorId || ''
    careLevelId.value = row.careLevelId || ''
    drawerOpen.value = true
  } catch {
    ElMessage.error(workbench.errorMessage.value || '详情加载失败')
  }
}

function requireText(value: string, label: string, max = 500): string | null {
  const text = value.trim()
  if (!text) {
    ElMessage.warning(`请填写${label}`)
    return null
  }
  if (text.length > max) {
    ElMessage.warning(`${label}不能超过 ${max} 字`)
    return null
  }
  return text
}

async function admit() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const payload = {
    attendingDoctorId: attendingDoctorId.value.trim() || undefined,
    residentDoctorId: residentDoctorId.value.trim() || undefined,
    careLevelId: careLevelId.value.trim() || undefined,
    version: row.version,
  }
  const key = stableWriteKey(admitKey, { encounterId: row.encounterId, ...payload })
  try {
    await workbench.admit(row.encounterId, payload, key)
    resetWriteKey(admitKey)
    ElMessage.success('已正式入院')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '入院失败')
  }
}

async function transfer() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const bedId = requireText(transferBedId.value, '目标床位', 32)
  const reason = requireText(transferReason.value, '转床原因')
  if (!bedId || !reason) {
    return
  }
  const payload = { targetBedId: bedId, reason, version: row.version }
  const key = stableWriteKey(transferKey, { encounterId: row.encounterId, ...payload })
  try {
    await workbench.transfer(row.encounterId, payload, key)
    resetWriteKey(transferKey)
    ElMessage.success('已转床')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '转床失败')
  }
}

async function reissue() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const reason = requireText(reissueReason.value, '重发原因')
  if (!reason) {
    return
  }
  const key = stableWriteKey(reissueKey, { encounterId: row.encounterId, reason, version: row.version })
  try {
    await workbench.reissue(row.encounterId, reason, row.version, key)
    resetWriteKey(reissueKey)
    ElMessage.success('已重发住院号')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '重发失败')
  }
}

async function recommend() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  if (!row.admittingDepartmentId) {
    ElMessage.warning('当前住院记录没有入院科室，不能推荐医生')
    return
  }
  const payload = {
    departmentId: row.admittingDepartmentId,
    specialtyCode: specialtyCode.value.trim() || undefined,
    includeWorkload: includeWorkload.value,
  }
  const key = stableWriteKey(recommendKey, { encounterId: row.encounterId, ...payload })
  try {
    await workbench.recommendDoctor(row.encounterId, payload, key)
    resetWriteKey(recommendKey)
  } catch {
    ElMessage.error(workbench.errorMessage.value || '推荐失败')
  }
}

function pickCandidate(candidate: DoctorCandidate) {
  assignDoctorId.value = candidate.doctorId
}

async function assignDoctor() {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const doctorId = requireText(assignDoctorId.value, '医生编号', 32)
  const role = assignRole.value.trim()
  if (!doctorId) {
    return
  }
  if (role !== 'ATTENDING' && role !== 'RESIDENT') {
    ElMessage.warning('请选择医生角色')
    return
  }
  const recommendation = workbench.recommendation.value
  const fromRecommendation = recommendation?.candidates.some((item) => item.doctorId === doctorId) ?? false
  const payload = {
    doctorId,
    role,
    recommendationId: fromRecommendation ? recommendation?.recommendationId : undefined,
  }
  const key = stableWriteKey(assignKey, { encounterId: row.encounterId, ...payload })
  try {
    await workbench.assignDoctor(row.encounterId, payload, key)
    resetWriteKey(assignKey)
    ElMessage.success('已分派医生')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '分派失败')
  }
}

async function acceptDoctor(assignmentId: string, version?: number) {
  const row = workbench.detail.value
  if (!row) {
    return
  }
  const key = stableWriteKey(acceptKey, { assignmentId, version })
  try {
    await workbench.acceptDoctor(assignmentId, row.encounterId, version, key)
    resetWriteKey(acceptKey)
    ElMessage.success('已接诊')
  } catch {
    ElMessage.error(workbench.errorMessage.value || '接诊失败')
  }
}
</script>

<template>
  <AppShell title="住院工作台">
    <p class="who">{{ auth.username || '未登录' }} · {{ auth.roles.join('、') || '无角色' }}</p>
    <p v-if="workbench.errorMessage.value" class="error">{{ workbench.errorMessage.value }}</p>
    <div class="kpis" v-loading="workbench.loading.value">
      <el-card shadow="never"><strong>{{ workbench.inHospitalCount.value }}</strong><span>在院</span></el-card>
      <el-card shadow="never"><strong>{{ workbench.preAdmissionCount.value }}</strong><span>预住院</span></el-card>
      <el-card shadow="never"><strong>{{ workbench.pendingAcceptCount.value }}</strong><span>待接收</span></el-card>
      <el-card shadow="never"><strong>{{ workbench.emptyBedCount.value }}</strong><span>空床</span></el-card>
    </div>
    <el-alert
      v-if="criticalAlerts > 0"
      type="error"
      show-icon
      :closable="false"
      :title="`有 ${criticalAlerts} 条危急值未签收，请优先处置`"
      class="alert-banner"
      @click="router.push('/handover')"
    />
    <div class="todos">
      <button
        v-for="todo in todos"
        :key="todo.label"
        type="button"
        class="todo"
        :class="{ active: todo.count > 0 }"
        @click="router.push(todo.path)"
      >
        <el-tag :type="todo.count > 0 ? todo.level : 'info'" size="small">{{ todo.count }}</el-tag>
        <span>{{ todo.label }}</span>
        <span class="todo-go">处理 →</span>
      </button>
    </div>
    <WorkbenchDashboard
      :in-hospital="workbench.inHospitalCount.value"
      :pre-admission="workbench.preAdmissionCount.value"
      :pending-accept="workbench.pendingAcceptCount.value"
      :empty-beds="workbench.emptyBedCount.value"
      :encounters="workbench.encounters.value"
    />
    <el-card shadow="never" header="我的在院患者">
      <el-table :data="workbench.encounters.value" row-key="encounterId" @row-click="openRow">
        <el-table-column prop="inpatientNo" label="住院号" min-width="170" />
        <el-table-column prop="patientId" label="患者编号" width="100" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="row.status === 'IN_HOSPITAL' ? 'success' : 'warning'" size="small">
              {{ row.status === 'IN_HOSPITAL' ? '在院' : row.status === 'PRE_ADMISSION' ? '预住院' : row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="admissionDiagnosisName" label="诊断" min-width="150" />
        <el-table-column label="责任医生" width="110">
          <template #default="{ row }">{{ row.attendingDoctorId || '未分配' }}</template>
        </el-table-column>
        <el-table-column label="住院医师" width="110">
          <template #default="{ row }">{{ row.residentDoctorId || '未分配' }}</template>
        </el-table-column>
        <el-table-column label="床位" width="100">
          <template #default="{ row }">{{ row.bedId || '未分床' }}</template>
        </el-table-column>
        <el-table-column label="入院时间" width="170">
          <template #default="{ row }">{{ row.admissionTime ? row.admissionTime.replace('T', ' ').slice(0, 16) : '—' }}</template>
        </el-table-column>
        <el-table-column label="预计出院" width="120">
          <template #default="{ row }">{{ row.expectedDischargeDate || '—' }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-drawer v-model="drawerOpen" title="住院详情" size="520px">
      <template v-if="workbench.detail.value">
        <p>住院号 {{ workbench.detail.value.inpatientNo }} · {{ workbench.detail.value.status }}</p>
        <p>诊断 {{ workbench.summary.value?.currentDiagnosis?.join('、') || '—' }}</p>
        <h4>床位历史</h4>
        <ul>
          <li v-for="item in workbench.bedHistory.value" :key="item.assignmentId">
            {{ item.assignmentType }} · {{ item.status }} · 床 {{ item.bedId }}
          </li>
        </ul>
        <h4>时间轴</h4>
        <ul>
          <li v-for="item in workbench.timeline.value" :key="item.eventId">{{ item.occurredAt }} {{ item.title }}</li>
        </ul>
        <h4>责任医生</h4>
        <ul>
          <li v-for="item in workbench.doctorAssignments.value" :key="item.assignmentId">
            {{ item.role }} {{ item.doctorName || item.doctorId }} {{ item.status }}
            <el-button
              v-if="canAcceptDoctor && item.status === 'ACTIVE'"
              link
              type="primary"
              :loading="workbench.saving.value"
              :disabled="workbench.saving.value"
              @click="acceptDoctor(item.assignmentId, item.version)"
            >接诊</el-button>
          </li>
        </ul>
        <div v-if="workbench.recommendation.value" class="candidates">
          <h4>推荐医生</h4>
          <button
            v-for="candidate in workbench.recommendation.value.candidates"
            :key="candidate.doctorId"
            type="button"
            class="candidate"
            @click="pickCandidate(candidate)"
          >
            <strong>#{{ candidate.rank }} {{ candidate.doctorName || candidate.doctorId }}</strong>
            <span>在管 {{ candidate.activePatientCount ?? '—' }} · 评分 {{ candidate.score }}</span>
            <small>{{ candidate.reasons.join('；') }}</small>
          </button>
        </div>
        <div class="actions">
          <template v-if="canAdmit">
            <el-input v-model="attendingDoctorId" placeholder="责任医生" />
            <el-input v-model="residentDoctorId" placeholder="住院医生" />
            <el-input v-model="careLevelId" placeholder="护理级别" />
            <el-button
              type="primary"
              :loading="workbench.saving.value"
              :disabled="workbench.saving.value"
              @click="admit"
            >正式入院</el-button>
          </template>
          <template v-if="canTransferOrReissue">
            <el-input v-model="transferBedId" placeholder="目标床位" />
            <el-input v-model="transferReason" placeholder="转床原因" />
            <el-button
              :loading="workbench.saving.value"
              :disabled="workbench.saving.value"
              @click="transfer"
            >转床</el-button>
            <el-input v-model="reissueReason" placeholder="重发住院号原因" />
            <el-button
              :loading="workbench.saving.value"
              :disabled="workbench.saving.value"
              @click="reissue"
            >重发住院号</el-button>
          </template>
          <template v-if="canRecommendDoctor || canAssignDoctor">
            <el-input v-model="assignDoctorId" placeholder="医生编号" />
            <el-select v-model="assignRole">
              <el-option label="责任医生" value="ATTENDING" />
              <el-option label="住院医生" value="RESIDENT" />
            </el-select>
          </template>
          <template v-if="canRecommendDoctor">
            <el-input v-model="specialtyCode" placeholder="专科编码，可空" />
            <el-switch v-model="includeWorkload" active-text="纳入在管负荷" />
            <el-button
              :loading="workbench.saving.value"
              :disabled="workbench.saving.value"
              @click="recommend"
            >推荐医生</el-button>
          </template>
          <el-button
            v-if="canAssignDoctor"
            type="primary"
            plain
            :loading="workbench.saving.value"
            :disabled="workbench.saving.value"
            @click="assignDoctor"
          >分派医生</el-button>
        </div>
      </template>
    </el-drawer>
  </AppShell>
</template>

<style scoped>
.who,
.error {
  margin: 0 0 12px;
}

.error {
  color: var(--danger);
}

.kpis {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.alert-banner { margin-bottom: 12px; cursor: pointer; }
.todos {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}
.todo {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: 12px;
  background: var(--surface);
  color: var(--fg);
  cursor: pointer;
  text-align: left;
  font-size: 14px;
}
.todo.active { border-color: var(--accent); }
.todo-go { margin-left: auto; color: var(--muted); font-size: 12px; }
@media (max-width: 1100px) { .todos { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
.kpis strong {
  display: block;
  font-size: 28px;
}

.actions,
.candidates {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 12px;
}

.candidate {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px;
  text-align: left;
  background: var(--surface);
  border: 1px solid var(--border);
}

@media (max-width: 800px) {
  .kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
