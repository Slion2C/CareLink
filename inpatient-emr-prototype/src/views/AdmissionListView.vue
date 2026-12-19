<template>
  <div class="admission-page">
    <!-- 顶部：患者状态栏（可点击联动筛选下方列表） -->
    <div class="status-bar">
      <div class="status-pills">
        <button
          v-for="tab in statusTabs"
          :key="tab.key"
          type="button"
          class="status-pill"
          :class="[`tone-${tab.tone}`, { active: activeFilter === tab.key }]"
          @click="activeFilter = tab.key"
        >
          <span class="pill-dot"></span>
          <span class="pill-label">{{ tab.label }}</span>
          <strong class="pill-count mono">{{ tab.count }}</strong>
        </button>
      </div>
      <div class="status-bar-right">
        <el-input
          v-model="keyword"
          size="small"
          clearable
          placeholder="搜索姓名 / 住院号 / 诊断"
          style="width: 210px"
        />
      </div>
    </div>

    <div class="section-card">
      <div class="section-title">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span>住院申请与在院记录（幂等接收 + 急诊绿色通道）</span>
          <span v-if="activeFilter !== 'ALL'" class="badge badge-info">
            已筛选 {{ filteredList.length }} / {{ list.length }} 条
          </span>
        </div>
        <el-button type="primary" @click="createVisible = true">新建住院申请 / 绿通</el-button>
      </div>
      <div class="section-body" style="padding-top: 8px">
        <table v-if="filteredList.length" class="proto-table">
          <thead>
            <tr>
              <th>申请时间</th>
              <th>住院号</th>
              <th>患者与通道标识</th>
              <th>病情 / 隔离</th>
              <th>拟收诊断</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <template v-for="row in filteredList" :key="row.id">
              <tr
                class="patient-row"
                :class="{ expanded: expandedId === row.id }"
                @click="toggleRow(row.id)"
              >
                <td class="mono">{{ row.submittedAt }}</td>
                <td class="mono">{{ row.admissionNo || '未生成' }}</td>
                <td>
                  <span class="row-chevron" :class="{ rotated: expandedId === row.id }">▸</span>
                  <strong>{{ row.patientName }}</strong>
                  <span style="color: var(--muted); font-size: 12px">（{{ row.gender }}/{{ row.age }}）</span>
                  <span v-if="row.greenChannel" class="badge badge-danger" style="margin-left: 6px">急诊绿通</span>
                  <span v-if="row.missingInfoFlag" class="badge badge-warning" style="margin-left: 4px">待补资料</span>
                </td>
                <td>
                  <span class="badge" :class="row.severity === 'CRITICAL' ? 'badge-danger' : row.severity === 'SERIOUS' ? 'badge-warning' : 'badge-neutral'">
                    {{ SEVERITY_LABEL[row.severity] }}
                  </span>
                  <span v-if="row.isolationLevel !== '无'" class="badge badge-info" style="margin-left: 4px">
                    {{ row.isolationLevel }}
                  </span>
                </td>
                <td>{{ row.diagnosis }}</td>
                <td>
                  <span class="badge" :class="row.status === 'ADMITTED' ? 'badge-success' : row.status === 'SUBMITTED' ? 'badge-warning' : 'badge-info'">
                    {{ statusLabel(row.status) }}
                  </span>
                </td>
                <td @click.stop>
                  <el-space size="small">
                    <el-button
                      v-if="row.status === 'SUBMITTED'"
                      type="primary"
                      size="small"
                      :loading="acceptingId === row.id"
                      @click="handleAccept(row)"
                    >
                      接收生成住院号
                    </el-button>
                    <el-button
                      v-if="row.status === 'ACCEPTED' || row.status === 'WAIT_BED'"
                      size="small"
                      @click="router.push('/inpatient/beds')"
                    >
                      分配床位
                    </el-button>
                    <el-button size="small" text type="primary" @click="toggleRow(row.id)">
                      {{ expandedId === row.id ? '收起' : '详情' }}
                    </el-button>
                  </el-space>
                </td>
              </tr>

              <!-- 展开后的患者基础信息与快捷联动面板 -->
              <tr v-if="expandedId === row.id" class="expand-detail-row">
                <td colspan="7" class="expand-detail-cell">
                  <div class="detail-grid">
                    <div class="detail-card">
                      <div class="detail-card-title">基础身份与来源</div>
                      <div class="detail-kv"><span>患者 ID</span><strong class="mono">{{ row.patientId }}</strong></div>
                      <div class="detail-kv"><span>姓名 / 性别 / 年龄</span><strong>{{ row.patientName }}（{{ row.gender }} / {{ row.age }}岁）</strong></div>
                      <div class="detail-kv"><span>住院号</span><strong class="mono">{{ row.admissionNo || '待接收生成' }}</strong></div>
                      <div class="detail-kv"><span>就诊来源</span><span>{{ row.sourceVisit }}</span></div>
                      <div class="detail-kv"><span>申请 / 入科</span><span class="mono">{{ row.submittedAt }} / {{ row.admittedAt || '未入科' }}</span></div>
                    </div>

                    <div class="detail-card">
                      <div class="detail-card-title">病区与诊疗信息</div>
                      <div class="detail-kv"><span>拟收科室</span><strong>{{ row.department }}</strong></div>
                      <div class="detail-kv"><span>病区 / 床位</span><strong class="mono">{{ row.wardName }} · {{ row.bedCode || '待分配' }}</strong></div>
                      <div class="detail-kv"><span>经治医师</span><strong>{{ row.attendingDoctor }}</strong></div>
                      <div class="detail-kv"><span>拟收诊断</span><strong>{{ row.diagnosis }}</strong></div>
                      <div class="detail-kv" v-if="row.idempotencyKey"><span>幂等键</span><span class="mono">{{ row.idempotencyKey }}</span></div>
                    </div>

                    <div class="detail-card">
                      <div class="detail-card-title">风险与护理标识</div>
                      <div class="detail-kv">
                        <span>病情 / 优先级</span>
                        <span>
                          <span class="badge" :class="row.severity === 'CRITICAL' ? 'badge-danger' : row.severity === 'SERIOUS' ? 'badge-warning' : 'badge-neutral'">{{ SEVERITY_LABEL[row.severity] }}</span>
                          <span class="badge badge-neutral mono" style="margin-left: 4px">{{ priorityLabel(row.priority) }}</span>
                        </span>
                      </div>
                      <div class="detail-kv"><span>护理级别</span><strong>{{ row.nursingLevel }}</strong></div>
                      <div class="detail-kv"><span>隔离要求</span><strong>{{ row.isolationLevel }}</strong></div>
                      <div class="detail-kv">
                        <span>医保类型</span>
                        <span style="display: inline-flex; align-items: center; gap: 6px; flex-wrap: wrap">
                          <el-select
                            :model-value="row.insuranceType || 'SELF_PAY'"
                            size="small"
                            style="width: 112px"
                            @change="(v: InsuranceType) => updateInsurance(row, v)"
                          >
                            <el-option label="职工医保" value="EMPLOYEE_MI" />
                            <el-option label="居民医保" value="RESIDENT_MI" />
                            <el-option label="自费" value="SELF_PAY" />
                            <el-option label="商保" value="COMMERCIAL" />
                            <el-option label="异地医保" value="CROSS_PROVINCE" />
                          </el-select>
                          <span v-if="row.insuranceOverridden" class="badge badge-warning">已人工修正</span>
                        </span>
                      </div>
                      <div class="detail-kv">
                        <span>过敏史</span>
                        <span v-if="row.allergies.length" class="allergy-list">
                          <span v-for="(al, i) in row.allergies" :key="i" class="badge badge-danger">{{ al }}</span>
                        </span>
                        <span v-else style="color: var(--muted)">暂无记录</span>
                      </div>
                      <div class="detail-kv" v-if="row.greenChannel || row.missingInfoFlag">
                        <span>通道提示</span>
                        <span>
                          <span v-if="row.greenChannel" class="badge badge-danger">急诊绿色通道</span>
                          <span v-if="row.missingInfoFlag" class="badge badge-warning" style="margin-left: 4px">待补资料</span>
                        </span>
                      </div>
                      <div class="detail-kv" v-if="row.replacedByAdmissionNo">
                        <span>重发留痕</span>
                        <span class="mono" style="font-size: 11px">新号：{{ row.replacedByAdmissionNo }}</span>
                      </div>
                    </div>
                  </div>

                  <div class="detail-actions">
                    <el-button v-if="row.bedCode" size="small" plain type="primary" @click="locateBed(row)">
                      在 CAD 平面图定位（{{ row.bedCode }}）
                    </el-button>
                    <el-button
                      v-if="row.admissionNo && (row.status === 'WAIT_BED' || row.status === 'ACCEPTED')"
                      size="small"
                      plain
                      type="warning"
                      @click="handleReissueAdmissionNo(row)"
                    >
                      作废并重发住院号
                    </el-button>
                    <template v-if="row.admissionNo">
                      <el-button size="small" plain @click="jumpTo(row, 'emr')">病历编辑器与质控</el-button>
                      <el-button size="small" plain @click="jumpTo(row, 'orders')">医嘱与 AI 意图</el-button>
                      <el-button size="small" plain @click="jumpTo(row, 'archives')">留痕对比与审计</el-button>
                      <el-button size="small" plain @click="jumpTo(row, 'discharge')">多类型出院结算</el-button>
                    </template>
                  </div>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
        <el-empty v-else description="当前筛选条件下暂无患者记录" :image-size="56" />
      </div>
    </div>

    <el-dialog v-model="createVisible" title="新建住院申请 / 急诊绿色通道" width="480px">
      <el-form label-width="104px">
        <el-form-item label="急诊绿色通道">
          <el-switch v-model="form.greenChannel" active-text="先抢救入科，后补身份/医保" />
        </el-form-item>
        <el-form-item label="患者姓名">
          <el-input v-model="form.patientName" :placeholder="form.greenChannel ? '可留空自动标为无名氏' : '请输入患者姓名'" />
        </el-form-item>
        <el-form-item label="隔离需求">
          <el-select v-model="form.isolationLevel" style="width: 100%">
            <el-option label="无隔离" value="无" />
            <el-option label="接触隔离（如多重耐药）" value="接触隔离" />
            <el-option label="飞沫隔离" value="飞沫隔离" />
            <el-option label="空气隔离" value="空气隔离" />
          </el-select>
        </el-form-item>
        <el-form-item label="拟收诊断"><el-input v-model="form.diagnosis" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" @click="handleCreate">提交申请</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import { SEVERITY_LABEL, type AdmissionRecord, type InsuranceType } from '@/types'

type FilterKey = 'ALL' | 'ADMITTED' | 'WAIT_BED' | 'SUBMITTED' | 'CRITICAL' | 'GREEN' | 'ISOLATION'

const api = useInpatientApi()
const router = useRouter()
const ctx = useInpatientContextStore()
const list = ref<AdmissionRecord[]>([])
const acceptingId = ref('')
const createVisible = ref(false)
const activeFilter = ref<FilterKey>('ALL')
const keyword = ref('')
const expandedId = ref('')

const form = reactive({
  greenChannel: false,
  patientName: '周志强',
  isolationLevel: '无' as AdmissionRecord['isolationLevel'],
  diagnosis: '支气管扩张伴感染',
})

const statusTabs = computed(() => [
  { key: 'ALL' as FilterKey, label: '全部', tone: 'neutral', count: list.value.length },
  {
    key: 'ADMITTED' as FilterKey,
    label: '已在院',
    tone: 'success',
    count: list.value.filter((r) => r.status === 'ADMITTED').length,
  },
  {
    key: 'WAIT_BED' as FilterKey,
    label: '待分床',
    tone: 'info',
    count: list.value.filter((r) => r.status === 'WAIT_BED' || r.status === 'ACCEPTED').length,
  },
  {
    key: 'SUBMITTED' as FilterKey,
    label: '待接收',
    tone: 'warning',
    count: list.value.filter((r) => r.status === 'SUBMITTED').length,
  },
  {
    key: 'CRITICAL' as FilterKey,
    label: '病危 / 病重',
    tone: 'danger',
    count: list.value.filter((r) => r.severity === 'CRITICAL' || r.severity === 'SERIOUS').length,
  },
  {
    key: 'GREEN' as FilterKey,
    label: '急诊绿通',
    tone: 'danger',
    count: list.value.filter((r) => r.greenChannel).length,
  },
  {
    key: 'ISOLATION' as FilterKey,
    label: '需隔离',
    tone: 'info',
    count: list.value.filter((r) => r.isolationLevel !== '无').length,
  },
])

const filteredList = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return list.value.filter((row) => {
    if (activeFilter.value === 'ADMITTED' && row.status !== 'ADMITTED') return false
    if (activeFilter.value === 'WAIT_BED' && row.status !== 'WAIT_BED' && row.status !== 'ACCEPTED') return false
    if (activeFilter.value === 'SUBMITTED' && row.status !== 'SUBMITTED') return false
    if (activeFilter.value === 'CRITICAL' && row.severity !== 'CRITICAL' && row.severity !== 'SERIOUS') return false
    if (activeFilter.value === 'GREEN' && !row.greenChannel) return false
    if (activeFilter.value === 'ISOLATION' && row.isolationLevel === '无') return false

    if (!kw) return true
    return (
      row.patientName.toLowerCase().includes(kw) ||
      (row.admissionNo || '').toLowerCase().includes(kw) ||
      row.diagnosis.toLowerCase().includes(kw)
    )
  })
})

function statusLabel(status: AdmissionRecord['status']) {
  return {
    SUBMITTED: '待接收',
    ACCEPTED: '已接收',
    WAIT_BED: '待分床',
    ADMITTED: '已在院',
    DISCHARGED: '已出院',
    CANCELLED: '已取消',
  }[status] || status
}

function priorityLabel(p: AdmissionRecord['priority']) {
  return {
    ROUTINE: '常规',
    URGENT: '加急',
    CRITICAL: '危急',
  }[p] || p
}

function toggleRow(id: string) {
  expandedId.value = expandedId.value === id ? '' : id
}

function syncContext(row: AdmissionRecord) {
  if (!row.admissionNo) return
  ctx.setPatient({
    admissionNo: row.admissionNo,
    patientName: row.patientName,
    wardName: row.wardName,
    bedCode: row.bedCode,
    diagnosis: row.diagnosis,
    allergies: row.allergies || [],
  })
}

function locateBed(row: AdmissionRecord) {
  if (!row.bedCode) return
  syncContext(row)
  router.push({ path: '/inpatient/beds', query: { bedCode: row.bedCode } })
}

function jumpTo(row: AdmissionRecord, section: 'emr' | 'orders' | 'archives' | 'discharge') {
  if (!row.admissionNo) return
  syncContext(row)
  router.push({
    path: `/inpatient/patients/${row.admissionNo}/${section}`,
    query: row.bedCode ? { bedCode: row.bedCode, from: 'admission' } : undefined,
  })
}

async function load() {
  list.value = await api.getAdmissions()
}

async function handleAccept(row: AdmissionRecord) {
  acceptingId.value = row.id
  try {
    const res = await api.acceptAdmission(row.id, `IDEM-${row.id}`)
    await load()
    ElMessage.success(`接收成功，生成唯一住院号：${res.record.admissionNo}（幂等键已校验）`)
  } finally {
    acceptingId.value = ''
  }
}

async function handleCreate() {
  await api.createAdmission({
    patientName: form.patientName,
    greenChannel: form.greenChannel,
    isolationLevel: form.isolationLevel,
    diagnosis: form.diagnosis,
  })
  createVisible.value = false
  await load()
  ElMessage.success(form.greenChannel ? '急诊绿通患者已入候床队列，标注「待补资料」且不阻断抢救' : '住院申请已提交（SUBMITTED）')
}

function updateInsurance(row: AdmissionRecord, next: InsuranceType) {
  row.insuranceType = next
  row.insuranceOverridden = true
  ElMessage.success(`已更新「${row.patientName}」医保类型并标记为人工修正`)
}

async function handleReissueAdmissionNo(row: AdmissionRecord) {
  const oldNo = row.admissionNo
  if (!oldNo) return
  try {
    const { value: reason } = await ElMessageBox.prompt(
      `仅限尚未产生医嘱、护理执行和费用的误接收记录。确认作废旧住院号 ${oldNo} 并重新生成？`,
      '作废并重新生成住院号',
      {
        inputPlaceholder: '请输入重发原因（如：录入科室/身份有误）',
        inputValidator: (v) => (v && v.trim().length >= 2 ? true : '请填写至少 2 个字的重发原因'),
        confirmButtonText: '确认作废并重发',
        cancelButtonText: '取消',
        type: 'warning',
      },
    )
    const seq = String(Math.floor(100 + Math.random() * 899))
    const newNo = `IP20261219${seq}`
    row.replacedByAdmissionNo = newNo
    row.reissueReason = reason.trim()
    row.admissionNo = newNo
    ElMessage.warning(`旧号 ${oldNo} 已留痕作废，新住院号：${newNo}`)
  } catch {
    // 取消操作
  }
}

onMounted(load)
</script>

<style scoped>
.admission-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.status-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
}
.status-pills {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--bg);
  color: var(--fg);
  font-size: 12px;
  cursor: pointer;
  transition: all 0.15s ease;
}
.status-pill:hover {
  border-color: color-mix(in oklch, var(--accent) 50%, var(--border));
}
.status-pill.active {
  border-color: var(--accent);
  background: color-mix(in oklch, var(--accent-soft) 72%, var(--surface));
  color: var(--accent-text);
  font-weight: 600;
}
.pill-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--muted);
}
.tone-success .pill-dot { background: var(--success); }
.tone-info .pill-dot { background: var(--accent); }
.tone-warning .pill-dot { background: var(--warning); }
.tone-danger .pill-dot { background: var(--danger); }
.pill-count {
  font-size: 12px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--surface);
  border: 1px solid var(--border);
  line-height: 1.5;
}
.status-pill.active .pill-count {
  border-color: color-mix(in oklch, var(--accent) 35%, var(--border));
}

.patient-row {
  cursor: pointer;
  transition: background 0.14s ease;
}
.patient-row:hover {
  background: color-mix(in oklch, var(--accent-soft) 24%, var(--surface));
}
.patient-row.expanded {
  background: color-mix(in oklch, var(--accent-soft) 36%, var(--surface));
}
.row-chevron {
  display: inline-block;
  margin-right: 6px;
  font-size: 12px;
  color: var(--muted);
  transition: transform 0.16s ease;
}
.row-chevron.rotated {
  transform: rotate(90deg);
  color: var(--accent);
}
.expand-detail-row td.expand-detail-cell {
  background: var(--bg);
  padding: 12px 16px;
  border-top: none;
}
.detail-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 10px;
}
.detail-card {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.detail-card-title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--muted);
  padding-bottom: 4px;
  border-bottom: 1px dashed var(--border);
}
.detail-kv {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  font-size: 12px;
  color: var(--fg);
}
.detail-kv > span:first-child {
  color: var(--muted);
  white-space: nowrap;
}
.allergy-list {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  justify-content: flex-end;
}
.detail-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--border);
}
</style>
