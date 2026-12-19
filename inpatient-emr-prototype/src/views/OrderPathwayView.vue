<template>
  <div class="order-page">
    <!-- 顶部：AI 医嘱安全预审总览（联动危急值、过敏史、皮试锁与临床路径） -->
    <div class="section-card ai-audit-banner">
      <div class="audit-banner-row">
        <div class="audit-banner-left">
          <span class="badge badge-accent">AI 医嘱安全预审</span>
          <span class="audit-summary-text">
            已交叉核验 <strong>{{ ctx.patientName }}</strong> 的
            <strong>{{ orders.length }}</strong> 条医嘱、过敏史（{{ ctx.allergies.join('、') || '无' }}）
            <template v-if="activeCriticalAlerts.length">
              与 <strong>{{ activeCriticalAlerts.length }}</strong> 条未闭环危急值
            </template>
          </span>
        </div>
        <div class="audit-counts">
          <span v-if="aiStats.reject > 0" class="badge badge-danger">建议驳回 {{ aiStats.reject }}</span>
          <span v-if="aiStats.review > 0" class="badge badge-warning">提示复核 {{ aiStats.review }}</span>
          <span class="badge badge-success">预审通过 {{ aiStats.pass }}</span>
          <el-button
            v-if="pendingRejectOrder"
            size="small"
            type="danger"
            plain
            @click="adoptAiReject(pendingRejectOrder)"
          >
            一键采纳驳回（{{ shortName(pendingRejectOrder.content) }}）
          </el-button>
        </div>
      </div>
    </div>

    <div class="grid-2-1">
      <div class="section-card">
        <div class="section-title" style="flex-wrap: wrap; gap: 10px">
          <span>住院医嘱闭环（AI 预审 / 护士校对 / 皮试锁 / 高危药 / 退药拆分）</span>
          <PatientSwitchBar
            v-model="selectedAdmissionNo"
            :patients="patientOptions"
            @change="onPatientChange"
          />
        </div>
        <div class="section-body" style="padding: 0">
          <div class="order-scroll-wrap">
            <table class="proto-table order-table">
              <thead>
                <tr>
                  <th>类型</th>
                  <th>医嘱内容、安全标签与 AI 预审建议</th>
                  <th>频次</th>
                  <th>执行/剩余</th>
                  <th>状态</th>
                  <th>校对 / 停嘱</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="o in orders"
                  :key="o.id"
                  :class="{ 'row-ai-reject': getAiReview(o).level === 'REJECT' && o.status === 'PENDING_VERIFY' }"
                >
                  <td>
                    <span class="badge badge-neutral">{{ o.orderType }}</span>
                  </td>
                  <td>
                    <div style="display: flex; flex-wrap: wrap; gap: 5px; align-items: center">
                      <strong>{{ o.content }}</strong>
                      <span v-if="o.highRisk" class="badge badge-danger">高危药·双核</span>
                      <span v-if="o.isVerbal" class="badge badge-warning">口头医嘱·6h补录</span>
                      <span v-if="o.debtBypassFlag" class="badge badge-info">免欠费阻断·已记账</span>
                      <span v-if="o.skinTestRequired" class="badge badge-warning">皮试：{{ o.skinTestResult }}</span>
                    </div>

                    <!-- AI 预审卡片：深度耦合到每一条医嘱 -->
                    <div class="ai-review-chip" :class="`ai-${getAiReview(o).level.toLowerCase()}`">
                      <div class="ai-chip-head">
                        <span class="ai-chip-tag">
                          {{ getAiReview(o).label }}
                        </span>
                        <span class="ai-chip-conf mono">置信度 {{ Math.round(getAiReview(o).confidence * 100) }}%</span>
                        <button
                          type="button"
                          class="ai-expand-btn"
                          @click="toggleDetail(o.id)"
                        >
                          {{ expandedOrderIds.has(o.id) ? '收起依据 ▴' : '展开依据 ▾' }}
                        </button>
                      </div>
                      <div class="ai-chip-reason">{{ getAiReview(o).shortReason }}</div>

                      <div v-if="expandedOrderIds.has(o.id)" class="ai-chip-detail">
                        <div><strong>核验依据：</strong>{{ getAiReview(o).evidence }}</div>
                        <div v-if="getAiReview(o).suggestedAction" style="margin-top: 4px">
                          <strong>建议处置：</strong>{{ getAiReview(o).suggestedAction }}
                        </div>
                      </div>

                      <div
                        v-if="(o.status === 'PENDING_VERIFY' && getAiReview(o).level === 'REJECT') || (o.status === 'RETURNED' && getAiReview(o).revisionPrompt)"
                        class="ai-chip-actions"
                      >
                        <el-button
                          v-if="o.status === 'PENDING_VERIFY' && getAiReview(o).level === 'REJECT'"
                          size="small"
                          type="danger"
                          @click="adoptAiReject(o)"
                        >
                          采纳 AI 建议并驳回
                        </el-button>
                        <el-button
                          v-if="getAiReview(o).revisionPrompt"
                          size="small"
                          type="primary"
                          plain
                          @click="applyAiRevisionPrompt(getAiReview(o).revisionPrompt!)"
                        >
                          联动 AI 生成替代方案
                        </el-button>
                      </div>
                    </div>

                    <div v-if="o.rejectReason" class="reject-reason-box">
                      {{ o.rejectReason }}
                    </div>
                  </td>
                  <td class="mono">{{ o.dosageFreq }}</td>
                  <td class="mono" style="font-size: 12px">已 {{ o.executedCount }} / 余 {{ o.remainingCount }}</td>
                  <td><span class="badge" :class="orderBadge(o.status)">{{ orderLabel(o.status) }}</span></td>
                  <td>
                    <el-space size="small" wrap>
                      <el-button
                        v-if="o.status === 'PENDING_VERIFY'"
                        size="small"
                        type="primary"
                        plain
                        @click="verify(o, true)"
                      >
                        护士校对通过
                      </el-button>
                      <el-button
                        v-if="o.status === 'PENDING_VERIFY'"
                        size="small"
                        type="danger"
                        plain
                        @click="verify(o, false)"
                      >
                        {{ getAiReview(o).level === 'REJECT' ? '自定义驳回' : '驳回' }}
                      </el-button>
                      <el-button v-if="o.status === 'ACTIVE'" size="small" @click="stop(o)">停止医嘱</el-button>
                    </el-space>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>

      <div class="section-card">
        <div class="section-title">
          <span>AI 诊疗意图与替代医嘱生成（AC-04）</span>
        </div>
        <div class="section-body">
          <div class="quick-prompts">
            <span class="quick-label">快捷场景：</span>
            <el-button size="small" text type="danger" @click="applyAiRevisionPrompt('患者血清钾 6.8 mmol/L 危急值，停用静脉补钾，急查电解质+心电监护并按高钾血症处置。')">
              高钾危急值处置
            </el-button>
            <el-button size="small" text type="primary" @click="applyAiRevisionPrompt('患者青霉素类皮疹史且皮试未回传，将头孢哌酮舒巴坦替换为莫西沙星或左氧氟沙星抗感染。')">
              过敏替代抗菌药
            </el-button>
          </div>
          <el-input v-model="intentText" type="textarea" :rows="3" />
          <el-button type="primary" style="margin-top: 10px; width: 100%" :loading="parsing" @click="handleParse">
            AI 解析诊疗意图
          </el-button>

          <div v-if="actions.length" style="margin-top: 16px; display: flex; flex-direction: column; gap: 10px">
            <div style="font-size: 12px; color: var(--muted)">确认下达后进入「待护士校对」，校对通过后才生成护理任务：</div>
            <div class="intent-actions-scroll">
              <div v-for="a in actions" :key="a.id" class="action-card">
                <div style="display: flex; align-items: flex-start; gap: 8px">
                  <el-checkbox v-model="a.selected" />
                  <div style="flex: 1">
                    <div style="display: flex; justify-content: space-between; gap: 8px">
                      <strong style="font-size: 13px">{{ a.title }}</strong>
                      <span class="badge badge-info mono">{{ Math.round(a.confidence * 100) }}%</span>
                    </div>
                    <p style="font-size: 12px; color: var(--muted); margin-top: 3px">{{ a.detail }}</p>
                    <p v-for="(w, i) in a.warnings" :key="i" style="font-size: 11px; color: var(--warning); margin-top: 4px">⚠ {{ w }}</p>
                  </div>
                </div>
              </div>
            </div>
            <el-button type="primary" @click="handleConfirm">提交已勾选医嘱（进入待校对）</el-button>
          </div>

          <!-- 空态待命舱：消除大片空白，展示实时上下文、推荐模板与安全闭环 -->
          <div v-else class="ai-standby-panel">
            <div class="standby-section">
              <div class="standby-title">已挂载实时临床上下文</div>
              <div class="context-pills">
                <span class="ctx-pill ctx-danger" v-if="activeCriticalAlerts.length">
                  危急值：{{ activeCriticalAlerts[0].itemName }} {{ activeCriticalAlerts[0].valueText }}
                </span>
                <span class="ctx-pill ctx-warn" v-if="ctx.allergies.length">
                  过敏史：{{ ctx.allergies.join('、') }}
                </span>
                <span class="ctx-pill ctx-ok">
                  在院医嘱：{{ orders.length }} 条（待校对 {{ orders.filter((o) => o.status === 'PENDING_VERIFY').length }}）
                </span>
              </div>
            </div>

            <div class="standby-section">
              <div class="standby-title">点击直接发起 AI 意图解析</div>
              <div class="template-list">
                <button
                  type="button"
                  class="template-card"
                  @click="applyAiRevisionPrompt('患者血清钾 6.8 mmol/L 危急值，停用静脉补钾，急查电解质+心电监护并按高钾血症处置。')"
                >
                  <div class="tpl-head">
                    <strong>高钾危急值急诊处置包</strong>
                    <span class="badge badge-danger">优先</span>
                  </div>
                  <div class="tpl-desc">停用静脉补钾 · 急查电解质 · 心电监护</div>
                </button>
                <button
                  type="button"
                  class="template-card"
                  @click="applyAiRevisionPrompt('患者青霉素类皮疹史且皮试未回传，将头孢哌酮舒巴坦替换为莫西沙星或左氧氟沙星抗感染。')"
                >
                  <div class="tpl-head">
                    <strong>过敏 / 皮试未回替代抗菌药</strong>
                    <span class="badge badge-warning">推荐</span>
                  </div>
                  <div class="tpl-desc">切换呼吸喹诺酮类 · 避开 β-内酰胺交叉过敏</div>
                </button>
                <button
                  type="button"
                  class="template-card"
                  @click="applyAiRevisionPrompt('患者体温反复超过 38.5℃，补充退热对症支持与每日出入量监测医嘱。')"
                >
                  <div class="tpl-head">
                    <strong>发热对症与监护补录</strong>
                    <span class="badge badge-info">常规</span>
                  </div>
                  <div class="tpl-desc">物理/药物降温阈值 · 复测体温与出入量</div>
                </button>
              </div>
            </div>

            <div class="standby-section">
              <div class="standby-title">AI 医嘱安全闭环</div>
              <div class="pipeline-strip">
                <span class="pipe-step"><strong>①</strong> 意图解析</span>
                <span class="pipe-arrow">→</span>
                <span class="pipe-step"><strong>②</strong> 危急/过敏预审</span>
                <span class="pipe-arrow">→</span>
                <span class="pipe-step"><strong>③</strong> 人工确认待校对</span>
              </div>
            </div>
          </div>

          <RagTracePanel :trace="ragTrace" title="医嘱意图 RAG 检索依据" />
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import PatientSwitchBar, { type SwitchablePatient } from '@/components/PatientSwitchBar.vue'
import RagTracePanel from '@/components/RagTracePanel.vue'
import { runHierarchicalRag } from '@/mock/ragKnowledgeBase'
import { useInpatientApi } from '@/composables/useInpatient'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import { useNursingQueueStore } from '@/stores/nursingQueue'
import type { AdmissionRecord, CriticalValueAlert, InpatientOrder, IntentAction, OrderStatus } from '@/types'

interface AiOrderReview {
  level: 'REJECT' | 'REVIEW' | 'PASS'
  label: string
  confidence: number
  shortReason: string
  evidence: string
  suggestedAction?: string
  rejectDraft?: string
  revisionPrompt?: string
}

const route = useRoute()
const router = useRouter()
const api = useInpatientApi()
const ctx = useInpatientContextStore()
const nursingQueue = useNursingQueueStore()

const admissions = ref<AdmissionRecord[]>([])
const selectedAdmissionNo = ref(String(route.params.admissionNo || ctx.admissionNo))
const admissionNo = computed(() => selectedAdmissionNo.value || String(route.params.admissionNo || ctx.admissionNo))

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

const orders = ref<InpatientOrder[]>([])
const criticalValues = ref<CriticalValueAlert[]>([])
const expandedOrderIds = ref<Set<string>>(new Set())

const intentText = ref('患者高钾危急值后复查电解质，并按社区获得性肺炎路径开立左氧氟沙星替代青霉素。')
const parsing = ref(false)
const actions = ref<IntentAction[]>([])
const ragTrace = computed(() => runHierarchicalRag(`${intentText.value} ${ctx.allergies.join(' ')}`, { topK: 3 }))

const activeCriticalAlerts = computed(() =>
  criticalValues.value.filter(
    (cv) => cv.admissionNo === admissionNo.value && cv.status !== 'CLOSED',
  ),
)

const hasHighPotassiumAlert = computed(() =>
  activeCriticalAlerts.value.some((cv) => cv.itemName.includes('钾') || cv.valueText.includes('6.8')),
)

function getAiReview(o: InpatientOrder): AiOrderReview {
  // 规则 1：静脉氯化钾 + 未闭环高钾危急值 → 强烈建议立即驳回
  if (o.content.includes('氯化钾') && hasHighPotassiumAlert.value) {
    return {
      level: 'REJECT',
      label: 'AI 强烈建议驳回',
      confidence: 0.97,
      shortReason: '冲突：患者当前血钾 6.8 mmol/L（危急值未闭环），静脉补钾存在致死性心律失常风险。',
      evidence: '命中 LIS 危急值「血清钾 (K+) 6.8 mmol/L ↑↑（参考 3.5–5.3）」+ 高危药品双核规则。',
      suggestedAction: '建议立即驳回该补钾医嘱，通知值班医生复核并改为急查电解质 / 心电监护。',
      rejectDraft: '【AI 预审采纳驳回】患者当前血钾危急值 6.8 mmol/L ↑↑ 未闭环，静脉补钾存在严重高钾致心律失常风险，请立即复核并暂停补钾。',
      revisionPrompt: '患者血清钾 6.8 mmol/L 危急值，停用静脉补钾，急查电解质+心电监护并评估降钾方案。',
    }
  }

  // 规则 2：已避开青霉素过敏的呼吸喹诺酮类替代药 → 优先放行（避免误命中备注里的“避开青霉素”）
  if (o.content.includes('莫西沙星') || o.content.includes('左氧氟沙星')) {
    return {
      level: 'PASS',
      label: 'AI 预审通过',
      confidence: 0.94,
      shortReason: '已避开青霉素过敏史，符合社区获得性肺炎（非重症）路径用药。',
      evidence: '无已知交叉过敏冲突；常规监测体温及电解质变化（尤其合并高钾期）。',
    }
  }

  // 规则 3：β-内酰胺/头孢 + 青霉素过敏史 / 皮试 PENDING → 建议驳回并换药
  if ((o.content.includes('头孢') || o.content.includes('青霉素')) && (o.skinTestResult === 'PENDING' || ctx.allergies.some((a) => a.includes('青霉素')))) {
    return {
      level: 'REJECT',
      label: 'AI 建议驳回 / 换药',
      confidence: 0.92,
      shortReason: '皮试未回传且存在青霉素类过敏史（皮疹），叠加口头医嘱待补录。',
      evidence: `过敏档案：${ctx.allergies.join('、') || '青霉素类'}；皮试状态：${o.skinTestResult || 'PENDING'}；口头医嘱须 6h 内补录。`,
      suggestedAction: '建议保持驳回/拦截，改用呼吸喹诺酮类（如莫西沙星、左氧氟沙星）替代抗感染。',
      rejectDraft: '【AI 预审采纳驳回】皮试结果未回传且患者有青霉素类过敏史，请主管医生复核是否替换为喹诺酮类抗菌药。',
      revisionPrompt: '患者青霉素类皮疹史且皮试未回传，按社区获得性肺炎路径开立左氧氟沙星或莫西沙星替代抗感染。',
    }
  }

  // 规则 3：其他高危药或待补录口头医嘱 → 提示人工双核复核
  if (o.highRisk || o.isVerbal) {
    return {
      level: 'REVIEW',
      label: 'AI 提示重点复核',
      confidence: 0.84,
      shortReason: '涉及高危药品或口头医嘱补录，须完成双人核对与剂量校验后方可执行。',
      evidence: '命中院内高危药品双人核对及口头医嘱 6h 补录质控规则。',
      suggestedAction: '核对给药浓度、滴速及患者最新电解质/肾功能后确认通过。',
    }
  }

  // 规则 4：已避开过敏原的抗菌药或其他低风险医嘱 → 预审通过
  if (o.content.includes('莫西沙星') || o.content.includes('左氧氟沙星')) {
    return {
      level: 'PASS',
      label: 'AI 预审通过',
      confidence: 0.94,
      shortReason: '已避开青霉素过敏史，符合社区获得性肺炎（非重症）路径用药。',
      evidence: '无已知交叉过敏冲突；常规监测体温及电解质变化（尤其合并高钾期）。',
    }
  }

  return {
    level: 'PASS',
    label: 'AI 预审通过',
    confidence: 0.91,
    shortReason: '未检出过敏、危急值或临床路径冲突，风险等级低。',
    evidence: '已与当前患者过敏档案、在院诊断及未闭环危急值完成规则比对。',
  }
}

const aiStats = computed(() => {
  let reject = 0
  let review = 0
  let pass = 0
  for (const o of orders.value) {
    const r = getAiReview(o)
    if (r.level === 'REJECT') reject++
    else if (r.level === 'REVIEW') review++
    else pass++
  }
  return { reject, review, pass }
})

const pendingRejectOrder = computed(() =>
  orders.value.find((o) => o.status === 'PENDING_VERIFY' && getAiReview(o).level === 'REJECT') || null,
)

function shortName(content: string) {
  return content.length > 10 ? `${content.slice(0, 10)}…` : content
}

function toggleDetail(id: string) {
  const next = new Set(expandedOrderIds.value)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  expandedOrderIds.value = next
}

function orderLabel(s: OrderStatus) {
  return {
    DRAFT: '草稿',
    PENDING_VERIFY: '待护士校对',
    ACTIVE: '执行中',
    RETURNED: '已驳回',
    STOPPED: '已停止',
    COMPLETED: '已完成',
    CANCELLED: '已作废',
  }[s]
}
function orderBadge(s: OrderStatus) {
  return {
    DRAFT: 'badge-neutral',
    PENDING_VERIFY: 'badge-warning',
    ACTIVE: 'badge-success',
    RETURNED: 'badge-danger',
    STOPPED: 'badge-neutral',
    COMPLETED: 'badge-success',
    CANCELLED: 'badge-neutral',
  }[s]
}

async function load() {
  const [orderList, tasks, cvList, admList] = await Promise.all([
    api.getOrders(admissionNo.value),
    api.getNursingTasks(),
    api.getCriticalValues(),
    api.getAdmissions(),
  ])
  orders.value = orderList
  criticalValues.value = cvList
  admissions.value = admList
  nursingQueue.setPendingCount(tasks.filter((t) => t.status === 'PENDING').length)
}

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
  selectedAdmissionNo.value = admNo
  actions.value = []
  expandedOrderIds.value = new Set()
  router.replace(`/inpatient/patients/${admNo}/orders`)
  await load()
}

watch(
  () => ctx.admissionNo,
  async (nextAdm) => {
    if (nextAdm && nextAdm !== selectedAdmissionNo.value) {
      selectedAdmissionNo.value = nextAdm
      actions.value = []
      expandedOrderIds.value = new Set()
      await load()
    }
  },
)

async function handleParse() {
  parsing.value = true
  try {
    actions.value = await api.parseIntent(intentText.value)
  } finally {
    parsing.value = false
  }
}

async function applyAiRevisionPrompt(prompt: string) {
  intentText.value = prompt
  await handleParse()
  ElMessage.info('已将 AI 替代/处置建议填入右侧并触发意图解析')
}

async function adoptAiReject(o: InpatientOrder) {
  const review = getAiReview(o)
  try {
    await ElMessageBox.confirm(
      `确认采纳 AI 建议驳回「${o.content}」？\n\n驳回原因将自动写入：${review.rejectDraft || review.shortReason}`,
      '采纳 AI 驳回建议',
      { confirmButtonText: '确认采纳驳回', cancelButtonText: '取消', type: 'warning' },
    )
    await api.verifyOrder(o.id, false, review.rejectDraft || review.shortReason)
    await load()
    ElMessage.warning('已采纳 AI 建议并驳回医嘱，已退回医生待办')
  } catch (e: any) {
    if (e !== 'cancel') ElMessage.error(e.message)
  }
}

async function handleConfirm() {
  const created = await api.confirmOrders(admissionNo.value, actions.value)
  actions.value = []
  await load()
  ElMessage.success(`已提交 ${created.length} 条医嘱至「待护士校对」，未校对前不会执行`)
}

async function verify(o: InpatientOrder, approve: boolean) {
  try {
    if (!approve) {
      const review = getAiReview(o)
      const { value } = await ElMessageBox.prompt('请输入驳回原因（将退回医生修改）：', '驳回医嘱', {
        confirmButtonText: '确认驳回',
        cancelButtonText: '取消',
        inputValue: review.rejectDraft || '剂量或给药途径存疑，请主管医生复核',
      })
      await api.verifyOrder(o.id, false, value)
      ElMessage.warning('医嘱已驳回并退回医生待办')
    } else {
      const review = getAiReview(o)
      if (review.level === 'REJECT') {
        await ElMessageBox.confirm(
          `AI 预审提示高风险拦截：${review.shortReason}\n\n是否仍确认人工覆盖并通过校对？`,
          '高风险人工覆盖确认',
          { confirmButtonText: '已知风险，强制通过', cancelButtonText: '返回驳回', type: 'error' },
        )
      }
      await api.verifyOrder(o.id, true)
      ElMessage.success('护士校对通过，已生成护理执行任务')
    }
    await load()
  } catch (e: any) {
    if (e !== 'cancel') ElMessage.error(e.message)
  }
}

async function stop(o: InpatientOrder) {
  await api.stopOrder(o.id)
  await load()
  if (o.orderType === 'LONG' && o.remainingCount > 0) {
    ElMessage.warning(`已停止长期医嘱：保留已执行 ${o.executedCount} 次历史，剩余 ${o.remainingCount} 次已自动生成待退费项（REFUND_PENDING），可在出院结算页查看`)
  } else {
    ElMessage.info(`已停止医嘱：保留已执行 ${o.executedCount} 次历史`)
  }
}

onMounted(load)
</script>

<style scoped>
.order-page { display: flex; flex-direction: column; gap: 14px; }
.ai-audit-banner { padding: 10px 16px; margin-bottom: 0; }
.audit-banner-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.audit-banner-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.audit-summary-text { font-size: 12.5px; color: var(--fg); }
.audit-counts {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.row-ai-reject {
  background: color-mix(in oklch, var(--danger-soft) 35%, transparent);
}

.ai-review-chip {
  margin-top: 6px;
  padding: 7px 10px;
  border-radius: 8px;
  border: 1px solid var(--border);
  font-size: 12px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.ai-review-chip.ai-reject {
  border-color: color-mix(in oklch, var(--danger) 42%, var(--border));
  background: color-mix(in oklch, var(--danger-soft) 65%, var(--surface));
}
.ai-review-chip.ai-review {
  border-color: color-mix(in oklch, var(--warning) 42%, var(--border));
  background: color-mix(in oklch, var(--warning-soft) 65%, var(--surface));
}
.ai-review-chip.ai-pass {
  border-color: color-mix(in oklch, var(--accent) 30%, var(--border));
  background: color-mix(in oklch, var(--accent-soft) 45%, var(--surface));
}
.ai-chip-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.ai-chip-tag { font-weight: 700; font-size: 11.5px; }
.ai-reject .ai-chip-tag { color: var(--danger); }
.ai-review .ai-chip-tag { color: var(--warning); }
.ai-pass .ai-chip-tag { color: var(--accent-text); }
.ai-chip-conf { font-size: 11px; color: var(--muted); }
.ai-expand-btn {
  margin-left: auto;
  border: none;
  background: transparent;
  color: var(--accent);
  font-size: 11px;
  cursor: pointer;
  padding: 0;
}
.ai-chip-reason { color: var(--fg); line-height: 1.45; }
.ai-chip-detail {
  padding-top: 5px;
  border-top: 1px dashed var(--border);
  color: var(--muted);
  font-size: 11.5px;
  line-height: 1.5;
}
.ai-chip-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 4px;
}
.reject-reason-box {
  font-size: 12px;
  color: var(--danger);
  margin-top: 5px;
  padding-left: 8px;
  border-left: 2px solid var(--danger);
}
.quick-prompts {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  margin-bottom: 8px;
}
.quick-label { font-size: 12px; color: var(--muted); }
.order-scroll-wrap {
  max-height: calc(100vh - 280px);
  overflow-y: auto;
  overflow-x: auto;
  padding: 0 16px 12px;
}
.order-table thead th {
  position: sticky;
  top: 0;
  z-index: 2;
  background: var(--surface);
  box-shadow: inset 0 -1px 0 var(--border);
}
.intent-actions-scroll {
  max-height: calc(100vh - 440px);
  overflow-y: auto;
  display: grid;
  gap: 10px;
  padding-right: 4px;
}
.action-card { border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px; background: var(--bg); }

.ai-standby-panel {
  margin-top: 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.standby-section {
  border: 1px solid var(--border);
  border-radius: 10px;
  padding: 10px 12px;
  background: linear-gradient(180deg, color-mix(in oklch, var(--accent-soft) 32%, var(--surface)) 0%, var(--surface) 100%);
}
.standby-title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--muted);
  margin-bottom: 8px;
}
.context-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.ctx-pill {
  font-size: 11.5px;
  padding: 3px 8px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--fg);
}
.ctx-danger {
  border-color: color-mix(in oklch, var(--danger) 40%, var(--border));
  background: var(--danger-soft);
  color: var(--danger);
  font-weight: 600;
}
.ctx-warn {
  border-color: color-mix(in oklch, var(--warning) 40%, var(--border));
  background: var(--warning-soft);
  color: var(--warning);
}
.ctx-ok {
  border-color: color-mix(in oklch, var(--accent) 32%, var(--border));
  background: var(--accent-soft);
  color: var(--accent-text);
}
.template-list {
  display: grid;
  gap: 7px;
}
.template-card {
  width: 100%;
  text-align: left;
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 8px 10px;
  background: var(--surface);
  cursor: pointer;
  transition: border-color 0.15s ease, box-shadow 0.15s ease, transform 0.12s ease;
}
.template-card:hover {
  border-color: var(--accent);
  box-shadow: var(--shadow-sm);
  transform: translateY(-1px);
}
.tpl-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  color: var(--fg);
}
.tpl-desc {
  margin-top: 3px;
  font-size: 11.5px;
  color: var(--muted);
}
.pipeline-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  flex-wrap: wrap;
}
.pipe-step {
  font-size: 11.5px;
  color: var(--fg);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 999px;
  padding: 3px 9px;
}
.pipe-step strong { color: var(--accent); margin-right: 2px; }
.pipe-arrow { color: var(--muted); font-size: 12px; }
</style>
