<template>
  <div class="share-page">
    <!-- 顶部：开放接口契约说明 + 患者切换 -->
    <div class="section-card share-top-card">
      <div class="share-head">
        <div>
          <div class="share-title-row">
            <strong>门诊复诊 / 转科 / 转院摘要引用</strong>
            <span class="badge badge-info mono">J-01 · /summary</span>
            <span class="badge badge-info mono">J-05 · /emr-records</span>
          </div>
          <div class="share-sub">
            模拟 <code>/open/inpatient/v1</code> 只读共享接口：按调用场景与服务 <code>scope</code> 自动裁剪可引用病历与医嘱摘要。
          </div>
        </div>
        <el-space size="small" wrap>
          <el-button size="small" plain @click="showPayload = !showPayload">
            {{ showPayload ? '隐藏 JSON 载荷' : '查看 J-01 / J-05 JSON' }}
          </el-button>
          <el-button size="small" type="primary" @click="copySummary">复制引用摘要</el-button>
          <el-button size="small" @click="exportJson">导出 JSON</el-button>
        </el-space>
      </div>

      <div class="share-controls">
        <PatientSwitchBar
          v-model="selectedAdmissionNo"
          :patients="patientOptions"
          label="选择引用患者"
          @change="onPatientChange"
        />
        <div class="scope-switch">
          <el-radio-group v-model="sceneMode" size="small">
            <el-radio-button value="OUTPATIENT">门诊复诊引用</el-radio-button>
            <el-radio-button value="TRANSFER_DEPT">院内转科交接</el-radio-button>
            <el-radio-button value="TRANSFER_HOSP">跨院转院摘要</el-radio-button>
          </el-radio-group>
          <el-switch
            v-model="signedOnly"
            active-text="仅已签名/归档"
            inactive-text="含草稿预览"
            size="small"
          />
        </div>
      </div>
    </div>

    <!-- 主体：左摘要引用单 + 右 J-05 文书元数据列表 -->
    <div class="share-grid">
      <div class="section-card">
        <div class="section-title">
          <span>{{ sceneLabel }}（J-01 只读引用视图）</span>
          <span class="badge badge-success">服务鉴权模拟：READ_ONLY</span>
        </div>
        <div class="section-body" v-if="activePatient">
          <div class="ref-banner">
            <div class="ref-pat">
              <strong style="font-size: 16px">{{ activePatient.patientName }}</strong>
              <span>{{ activePatient.gender }} / {{ activePatient.age }}岁</span>
              <span class="badge badge-info mono">{{ activePatient.bedCode || '待分床' }}</span>
              <span class="badge badge-neutral mono">{{ activePatient.admissionNo }}</span>
              <span v-if="activePatient.allergies.length" class="badge badge-danger">
                过敏：{{ activePatient.allergies.join('、') }}
              </span>
            </div>
            <div class="ref-diag">
              <strong>主诊断：</strong>{{ activePatient.diagnosis }} ·
              <strong>科室/病区：</strong>{{ activePatient.department }} / {{ activePatient.wardName }} ·
              <strong>来源：</strong>{{ activePatient.sourceVisit }}
            </div>
          </div>

          <el-alert
            v-if="qcRevisionNotice"
            type="warning"
            show-icon
            :closable="false"
            style="margin-bottom: 12px"
            title="当前存在质控修订中版本（qcRevisionNotice = true）：默认仅对外返回最新有效归档版本"
          />

          <div class="ref-block" v-if="activeCriticals.length">
            <div class="ref-block-title danger-title">未闭环危急值警示</div>
            <div v-for="cv in activeCriticals" :key="cv.id" class="ref-alert mono">
              {{ cv.itemName }} {{ cv.valueText }}（参考 {{ cv.refRange }} · {{ cv.reportedAt }} · {{ cv.status }}）
            </div>
          </div>

          <div class="ref-block">
            <div class="ref-block-title">可引用病历核心摘录（{{ sharedDocs.length }} 份）</div>
            <div v-if="sharedDocs.length" class="excerpt-list">
              <div v-for="d in sharedDocs" :key="d.id" class="excerpt-card">
                <div class="excerpt-head">
                  <strong>{{ d.title }}</strong>
                  <span class="mono" style="font-size: 11px; color: var(--muted)">v{{ d.version }} · {{ d.updatedAt }}</span>
                  <span class="badge" :class="d.status === 'ARCHIVED' || d.status === 'SIGNED' ? 'badge-success' : 'badge-warning'">
                    {{ d.status === 'ARCHIVED' ? '已归档' : d.status === 'SIGNED' ? '已签名' : '草稿未签' }}
                  </span>
                </div>
                <div class="excerpt-body">
                  <p v-for="sec in d.sections.slice(0, 3)" :key="sec.key">
                    <strong>{{ sec.label }}：</strong>{{ sec.content || '［待补充］' }}
                  </p>
                </div>
              </div>
            </div>
            <el-empty
              v-else
              description="当前 scope（仅已签名/归档）下暂无可对外引用的文书，可关闭开关预览草稿"
              :image-size="48"
            />
          </div>

          <div class="ref-block">
            <div class="ref-block-title">在院有效医嘱摘要（{{ activeOrders.length }} 条）</div>
            <ul v-if="activeOrders.length" class="order-brief-list">
              <li v-for="o in activeOrders" :key="o.id">
                <span class="badge badge-neutral">{{ o.orderType }}</span>
                <span>{{ o.content }}</span>
                <span class="mono" style="color: var(--muted); font-size: 11.5px">{{ o.dosageFreq }}</span>
              </li>
            </ul>
            <div v-else style="font-size: 12px; color: var(--muted)">暂无执行中有效医嘱。</div>
          </div>

          <div class="ref-block">
            <div class="ref-block-title">场景引用建议</div>
            <p class="scene-note">{{ sceneGuidance }}</p>
          </div>
        </div>
      </div>

      <div class="section-card">
        <div class="section-title">
          <span>病历元数据清单（J-05）</span>
          <span class="mono" style="font-size: 11px; color: var(--muted)">GET /emr-records</span>
        </div>
        <div class="section-body">
          <div class="meta-list">
            <div v-for="d in patientDocs" :key="d.id" class="meta-card">
              <div class="meta-top">
                <strong>{{ d.title }}</strong>
                <span
                  class="badge"
                  :class="isShareable(d) ? 'badge-success' : 'badge-neutral'"
                >
                  {{ isShareable(d) ? '可引用' : '已裁剪' }}
                </span>
              </div>
              <div class="meta-row mono">
                <span>ID: {{ d.id }}</span>
                <span>类型: {{ d.docType }}</span>
                <span>v{{ d.version }}</span>
              </div>
              <div class="meta-row" style="color: var(--muted)">
                <span>状态：{{ d.status }}</span>
                <span>更新时间：{{ d.updatedAt }}</span>
              </div>
            </div>
            <el-empty v-if="!patientDocs.length" description="该患者暂无病历元数据" :image-size="48" />
          </div>
        </div>
      </div>
    </div>

    <!-- 可展开 JSON 载荷 -->
    <div v-if="showPayload" class="section-card">
      <div class="section-title">
        <span>模拟 Open API 响应载荷（J-01 / J-05）</span>
        <span class="badge badge-neutral mono">application/json</span>
      </div>
      <div class="section-body">
        <pre class="json-preview mono">{{ formattedPayload }}</pre>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import PatientSwitchBar, { type SwitchablePatient } from '@/components/PatientSwitchBar.vue'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import type { AdmissionRecord, CriticalValueAlert, EmrDocument, InpatientOrder } from '@/types'

type SceneMode = 'OUTPATIENT' | 'TRANSFER_DEPT' | 'TRANSFER_HOSP'

const api = useInpatientApi()
const ctx = useInpatientContextStore()

const admissions = ref<AdmissionRecord[]>([])
const docs = ref<EmrDocument[]>([])
const orders = ref<InpatientOrder[]>([])
const criticalValues = ref<CriticalValueAlert[]>([])

const selectedAdmissionNo = ref(ctx.admissionNo || '')
const sceneMode = ref<SceneMode>('OUTPATIENT')
const signedOnly = ref(true)
const showPayload = ref(false)

const patientOptions = computed<SwitchablePatient[]>(() => {
  const seen = new Set<string>()
  const list: SwitchablePatient[] = []
  for (const a of admissions.value) {
    if (a.admissionNo && !seen.has(a.admissionNo)) {
      seen.add(a.admissionNo)
      list.push({
        admissionNo: a.admissionNo,
        patientName: a.patientName,
        bedCode: a.bedCode,
        gender: a.gender,
        age: a.age,
        severity: a.severity,
        diagnosis: a.diagnosis,
        allergies: a.allergies,
      })
    }
  }
  return list
})

const activePatient = computed(() =>
  admissions.value.find((a) => a.admissionNo === selectedAdmissionNo.value) || null,
)

const patientDocs = computed(() =>
  docs.value.filter((d) => d.admissionNo === selectedAdmissionNo.value),
)

function isShareable(d: EmrDocument) {
  if (!signedOnly.value) return true
  return d.status === 'SIGNED' || d.status === 'ARCHIVED'
}

const sharedDocs = computed(() => patientDocs.value.filter(isShareable))

const qcRevisionNotice = computed(() =>
  patientDocs.value.some((d) => d.reviewStage === 'RETURNED_QC'),
)

const activeOrders = computed(() =>
  orders.value.filter((o) => o.admissionNo === selectedAdmissionNo.value && o.status === 'ACTIVE'),
)

const activeCriticals = computed(() =>
  criticalValues.value.filter((c) => c.admissionNo === selectedAdmissionNo.value && c.status !== 'CLOSED'),
)

const sceneLabel = computed(() => ({
  OUTPATIENT: '门诊复诊引用摘要',
  TRANSFER_DEPT: '院内转科交接摘要',
  TRANSFER_HOSP: '跨院转院病历摘要',
}[sceneMode.value]))

const sceneGuidance = computed(() => ({
  OUTPATIENT: '门诊复诊系统仅需读取已签名出院小结、主诊断、过敏史与随访用药，默认屏蔽草稿与内部质控讨论。',
  TRANSFER_DEPT: '院内转科重点传递未闭环危急值、隔离级别、有效长期医嘱与最新病程，确保病区交接不断链。',
  TRANSFER_HOSP: '跨院转院建议仅引用已签名并归档的正式版本（附内容哈希），避免传递未经上级医师审签的中间草稿。',
}[sceneMode.value]))

const j01j05Payload = computed(() => ({
  endpointSummary: `/open/inpatient/v1/inpatients/${selectedAdmissionNo.value}/summary`,
  endpointRecords: `/open/inpatient/v1/encounters/${selectedAdmissionNo.value}/emr-records`,
  scope: { sceneMode: sceneMode.value, signedOnly: signedOnly.value, access: 'READ_ONLY' },
  qcRevisionNotice: qcRevisionNotice.value,
  patient: activePatient.value
    ? {
        admissionNo: activePatient.value.admissionNo,
        patientName: activePatient.value.patientName,
        gender: activePatient.value.gender,
        age: activePatient.value.age,
        diagnosis: activePatient.value.diagnosis,
        allergies: activePatient.value.allergies,
        wardName: activePatient.value.wardName,
        bedCode: activePatient.value.bedCode,
      }
    : null,
  emrRecords: sharedDocs.value.map((d) => ({
    id: d.id,
    docType: d.docType,
    title: d.title,
    version: d.version,
    status: d.status,
    contentHash: d.contentHash || null,
    updatedAt: d.updatedAt,
  })),
  activeOrders: activeOrders.value.map((o) => ({
    id: o.id,
    orderType: o.orderType,
    content: o.content,
    dosageFreq: o.dosageFreq,
  })),
  unclosedCriticalValues: activeCriticals.value.map((c) => ({
    itemName: c.itemName,
    valueText: c.valueText,
    status: c.status,
  })),
}))

const formattedPayload = computed(() => JSON.stringify(j01j05Payload.value, null, 2))

async function onPatientChange(admNo: string) {
  const adm = admissions.value.find((a) => a.admissionNo === admNo)
  if (adm) {
    ctx.setPatient({
      admissionNo: adm.admissionNo || admNo,
      patientName: adm.patientName,
      wardName: adm.wardName,
      bedCode: adm.bedCode,
      diagnosis: adm.diagnosis,
      allergies: adm.allergies || [],
    })
  }
  orders.value = await api.getOrders(admNo)
}

async function copySummary() {
  if (!activePatient.value) return
  const lines = [
    `【${sceneLabel.value}】`,
    `患者：${activePatient.value.patientName}（${activePatient.value.gender}/${activePatient.value.age}岁 · ${activePatient.value.admissionNo}）`,
    `主诊断：${activePatient.value.diagnosis}`,
    `过敏史：${activePatient.value.allergies.join('、') || '无'}`,
    `可引用文书：${sharedDocs.value.map((d) => `${d.title}(v${d.version}/${d.status})`).join('；') || '无'}`,
    `有效医嘱：${activeOrders.value.map((o) => o.content).join('；') || '无'}`,
  ]
  try {
    await navigator.clipboard.writeText(lines.join('\n'))
    ElMessage.success('已复制摘要文本，可直接粘贴至门诊/转科/转院文书')
  } catch {
    ElMessage.info('浏览器未授权剪贴板，可点击「查看 J-01 / J-05 JSON」或导出 JSON')
  }
}

function exportJson() {
  const blob = new Blob([formattedPayload.value], { type: 'application/json;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `inpatient-summary-${selectedAdmissionNo.value || 'patient'}.json`
  a.click()
  URL.revokeObjectURL(url)
  ElMessage.success('已导出 J-01 / J-05 只读摘要 JSON')
}

onMounted(async () => {
  const [admList, docList, cvList] = await Promise.all([
    api.getAdmissions(),
    api.getEmrDocs(),
    api.getCriticalValues(),
  ])
  admissions.value = admList
  docs.value = docList
  criticalValues.value = cvList
  if (!selectedAdmissionNo.value && patientOptions.value.length) {
    selectedAdmissionNo.value = patientOptions.value[0].admissionNo
  }
  if (selectedAdmissionNo.value) {
    orders.value = await api.getOrders(selectedAdmissionNo.value)
  }
})
</script>

<style scoped>
.share-page { display: flex; flex-direction: column; gap: 14px; }
.share-top-card { padding: 14px 18px; }
.share-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.share-title-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 15px; }
.share-sub { font-size: 12px; color: var(--muted); margin-top: 4px; }
.share-controls {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding-top: 10px;
  border-top: 1px dashed var(--border);
}
.scope-switch { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.share-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.8fr) minmax(280px, 1fr);
  gap: 14px;
}
@media (max-width: 1080px) {
  .share-grid { grid-template-columns: 1fr; }
}
.ref-banner {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid color-mix(in oklch, var(--accent) 30%, var(--border));
  background: color-mix(in oklch, var(--accent) 5%, var(--surface));
  margin-bottom: 14px;
}
.ref-pat { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 6px; }
.ref-diag { font-size: 12.5px; color: var(--fg); }
.ref-block { margin-bottom: 14px; }
.ref-block-title { font-size: 12.5px; font-weight: 700; color: var(--fg); margin-bottom: 6px; }
.danger-title { color: var(--danger); }
.ref-alert {
  padding: 8px 10px;
  border-radius: 8px;
  background: color-mix(in oklch, var(--danger) 10%, var(--surface));
  border: 1px solid color-mix(in oklch, var(--danger) 30%, transparent);
  font-size: 12px;
  color: var(--danger);
}
.excerpt-list { display: flex; flex-direction: column; gap: 8px; }
.excerpt-card {
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg);
}
.excerpt-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 6px; }
.excerpt-body { font-size: 12.5px; display: grid; gap: 4px; line-height: 1.5; }
.order-brief-list { list-style: none; padding: 0; margin: 0; display: grid; gap: 6px; }
.order-brief-list li {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12.5px;
  padding: 6px 8px;
  border-radius: 8px;
  background: var(--bg);
  border: 1px solid var(--border);
}
.scene-note { font-size: 12px; color: var(--muted); line-height: 1.55; margin: 0; }
.meta-list { display: flex; flex-direction: column; gap: 8px; }
.meta-card {
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg);
}
.meta-top { display: flex; justify-content: space-between; align-items: center; gap: 6px; margin-bottom: 4px; }
.meta-row { display: flex; justify-content: space-between; gap: 8px; flex-wrap: wrap; font-size: 11px; }
.json-preview {
  margin: 0;
  padding: 12px;
  border-radius: 8px;
  background: var(--bg);
  border: 1px solid var(--border);
  font-size: 11.5px;
  max-height: 360px;
  overflow: auto;
}
</style>
