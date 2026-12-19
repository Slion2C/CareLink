<template>
  <div class="emr-workspace">
    <!-- 左侧：患者切换 + 病历文书与时效质控导航 -->
    <aside class="section-card qc-sidebar">
      <div class="section-title"><span>当前患者与文书</span></div>
      <div class="patient-switcher">
        <PatientSwitchBar
          v-model="selectedAdmissionNo"
          :patients="patientOptions"
          compact
          label="切换在院患者"
          @change="onPatientChange"
        />
      </div>
      <div class="qc-list">
        <button
          v-for="d in patientDocs"
          :key="d.id"
          type="button"
          class="qc-item"
          :class="{ active: d.id === selectedDocId }"
          @click="selectDoc(d.id)"
        >
          <div class="qc-head">
            <strong>{{ d.title }}</strong>
            <span class="qc-dot" :class="`dot-${d.qcStatus}`"></span>
          </div>
          <div class="qc-rule">{{ d.dueRule }}</div>
          <div class="qc-foot mono">
            <span :class="`txt-${d.qcStatus}`">
              {{ d.dueHoursLeft < 0 ? `已超时 ${Math.abs(d.dueHoursLeft)}h` : `剩余 ${d.dueHoursLeft}h` }}
            </span>
            <span>{{ stageLabel(d.reviewStage) }}</span>
          </div>
        </button>
        <el-empty v-if="!patientDocs.length" description="该患者暂无病历文书" :image-size="48" />
      </div>
    </aside>

    <!-- 中间：结构化病历编辑器 -->
    <div v-if="activeDoc" class="section-card" style="margin-bottom: 0">
      <div class="section-title" style="flex-wrap: wrap">
        <div style="display: flex; align-items: center; gap: 8px">
          <span>{{ activeDoc.title }} (v{{ activeDoc.version }})</span>
          <span class="badge" :class="activeDoc.reviewStage === 'RETURNED_QC' ? 'badge-danger' : 'badge-info'">
            {{ stageLabel(activeDoc.reviewStage) }}
          </span>
        </div>
        <el-space size="small" wrap>
          <el-button size="small" :disabled="isReadonly" @click="handleSave">保存新版本</el-button>
          <el-button
            v-if="activeDoc.reviewStage === 'RESIDENT_DRAFT' || activeDoc.reviewStage === 'RETURNED_QC'"
            size="small"
            type="warning"
            plain
            :disabled="isReadonly"
            @click="handleSubmitReview"
          >
            提交主治审核
          </el-button>
          <el-button
            size="small"
            type="primary"
            :disabled="isReadonly || activeDoc.evidence.gate === 'BLOCKED'"
            @click="handleSign"
          >
            主治审签锁定
          </el-button>
          <el-button
            size="small"
            type="success"
            plain
            :disabled="activeDoc.status === 'ARCHIVED'"
            @click="openArchiveModal"
          >
            Tool Calling 归档
          </el-button>
          <el-dropdown trigger="click" @command="handleExport">
            <el-button size="small" plain>导出 ▾</el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="doc">导出 Word 文档（.doc）</el-dropdown-item>
                <el-dropdown-item command="md">导出 Markdown（.md）</el-dropdown-item>
                <el-dropdown-item command="json">导出结构化 JSON（.json）</el-dropdown-item>
                <el-dropdown-item divided command="print">打印 / 另存 PDF</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </el-space>
      </div>

      <div class="section-body">
        <el-alert
          v-if="activeDoc.qcReturnReason"
          type="error"
          show-icon
          :closable="false"
          :title="`质控退回整改原因：${activeDoc.qcReturnReason}`"
          style="margin-bottom: 12px"
        />

        <!-- 跨源数值冲突拦截提示 -->
        <div v-for="cf in unresolvedConflicts" :key="cf.id" class="conflict-box">
          <div style="display: flex; justify-content: space-between; align-items: flex-start; gap: 10px">
            <div>
              <strong style="color: var(--danger)">⚠ 跨源事实冲突已拦截签字</strong>
              <p style="font-size: 12px; margin-top: 4px">
                正文描述为「<span style="text-decoration: line-through">{{ cf.wrongText }}</span>」，但
                <strong>{{ cf.sourceLabel }}</strong> 实测为 <strong>{{ cf.actualFact }}</strong>。
              </p>
            </div>
            <el-button size="small" type="danger" plain @click="fixConflict(cf)">一键替换为实测值</el-button>
          </div>
        </div>

        <div class="identity-box mono">
          住院号：{{ activeDoc.admissionNo }} · 姓名：{{ ctx.patientName }} · 床位：{{ ctx.bedCode }} · 过敏：{{ ctx.allergies.join('、') || '无' }}
        </div>

        <div v-for="sec in activeDoc.sections" :key="sec.key" class="section-item">
          <div class="sec-head">
            <label>
              {{ sec.label }}
              <span v-if="sec.required" style="color: var(--danger)">*</span>
            </label>
            <div style="display: flex; gap: 6px; align-items: center">
              <span v-if="sec.aiAssisted" class="badge badge-accent">AI 抽取</span>
              <span style="font-size: 11px; color: var(--muted)">{{ sec.sourceHint }}</span>
            </div>
          </div>
          <el-input
            v-model="sec.content"
            type="textarea"
            :rows="sec.key === 'present_illness' || sec.key === 'case_features' ? 3 : 2"
            :disabled="isReadonly"
            @input="editorStore.markDirty(true)"
          />
        </div>
      </div>
    </div>

    <!-- 右侧：证据门控与安全审计 -->
    <div v-if="activeDoc" class="section-card ai-guard-panel" style="margin-bottom: 0">
      <div class="section-title">
        <span>AI 安全护栏与证据门控</span>
        <span class="badge badge-accent">实时核验</span>
      </div>
      <div class="section-body">
        <EvidenceGateBadge :summary="activeDoc.evidence" />
        <RagTracePanel :trace="emrRagTrace" title="病历质控与指南 RAG 引用" compact />

        <!-- 文书完整度与 AI 辅助统计 -->
        <div class="doc-qc-card">
          <div class="qc-card-head">
            <strong>必填章节完整度</strong>
            <span class="mono">{{ filledRequiredCount }} / {{ requiredCount }}（{{ completionPercent }}%）</span>
          </div>
          <div class="qc-track">
            <div
              class="qc-fill"
              :class="{ 'fill-warn': completionPercent < 100 }"
              :style="{ width: `${completionPercent}%` }"
            ></div>
          </div>
          <div class="qc-pills">
            <span class="qc-pill">AI 抽取章节 {{ aiSectionCount }}</span>
            <span class="qc-pill">人工核对章节 {{ activeDoc.sections.length - aiSectionCount }}</span>
          </div>
        </div>

        <!-- 三级审签流转状态 -->
        <div class="sign-flow-card">
          <div class="flow-title">三级审签与归档进度</div>
          <div class="flow-steps">
            <div class="f-step done">
              <span class="f-dot">1</span>
              <span>住院医起草</span>
            </div>
            <div class="f-line" :class="{ active: activeDoc.reviewStage !== 'RESIDENT_DRAFT' }"></div>
            <div class="f-step" :class="{ done: activeDoc.status === 'SIGNED' || activeDoc.status === 'ARCHIVED', current: activeDoc.reviewStage === 'ATTENDING_REVIEW' || activeDoc.reviewStage === 'RETURNED_QC' }">
              <span class="f-dot">2</span>
              <span>主治审签</span>
            </div>
            <div class="f-line" :class="{ active: activeDoc.status === 'ARCHIVED' }"></div>
            <div class="f-step" :class="{ done: activeDoc.status === 'ARCHIVED' }">
              <span class="f-dot">3</span>
              <span>正式归档</span>
            </div>
          </div>
        </div>

        <div v-if="activeDoc.signedAt" class="sign-box">
          <strong>已电子签名（只读锁定）</strong>
          <p>签名人：{{ activeDoc.signedBy }} · {{ activeDoc.signedAt }}</p>
          <p class="mono">哈希：{{ activeDoc.contentHash }}</p>
          <p v-if="activeDoc.archiveNo" class="mono" style="color: var(--success)">归档号：{{ activeDoc.archiveNo }}</p>
          <el-button size="small" type="danger" plain style="margin-top: 6px" @click="simulateQcReturn">
            模拟质控退回修订
          </el-button>
        </div>

        <div class="guard-footer-note">
          <p>住院医师起草并提交审核，仅主治/主任医师可最终审签锁定；已归档病历退回后旧归档标 <code>SUPERSEDED</code>。</p>
        </div>
      </div>
    </div>

    <el-dialog v-model="archiveVisible" title="Tool Calling 归档确认（AC-06）" width="480px">
      <el-alert
        v-if="activeDoc?.status !== 'SIGNED'"
        type="warning"
        :closable="false"
        show-icon
        title="当前文书尚未完成主治审签，点击确认将演示安全网关拦截 Tool Calling 并写入审计日志。"
        style="margin-bottom: 12px"
      />
      <div class="tool-preview mono">
        <div><strong>tool:</strong> archive_emr_record</div>
        <div><strong>admissionNo:</strong> {{ activeDoc?.admissionNo }}</div>
        <div><strong>docTitle:</strong> {{ activeDoc?.title }} (v{{ activeDoc?.version }})</div>
        <div><strong>confirmToken:</strong> {{ ai.confirmToken }}</div>
      </div>
      <template #footer>
        <el-button @click="archiveVisible = false">取消</el-button>
        <el-button type="primary" @click="confirmArchive">确认调用 archive_emr_record</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import EvidenceGateBadge from '@/components/EvidenceGateBadge.vue'
import PatientSwitchBar, { type SwitchablePatient } from '@/components/PatientSwitchBar.vue'
import RagTracePanel from '@/components/RagTracePanel.vue'
import { runHierarchicalRag } from '@/mock/ragKnowledgeBase'
import { useInpatientApi } from '@/composables/useInpatient'
import { useAiAssistantStore } from '@/stores/aiAssistant'
import { useAuthStore } from '@/stores/auth'
import { useEmrEditorStore } from '@/stores/emrEditor'
import { useInpatientContextStore } from '@/stores/inpatientContext'
import type { AdmissionRecord, CrossSourceConflict, EmrDocument, EmrReviewStage } from '@/types'

const api = useInpatientApi()
const auth = useAuthStore()
const ctx = useInpatientContextStore()
const editorStore = useEmrEditorStore()
const ai = useAiAssistantStore()

const docs = ref<EmrDocument[]>([])
const admissions = ref<AdmissionRecord[]>([])
const selectedAdmissionNo = ref('')
const selectedDocId = ref('emr-101-first')
const archiveVisible = ref(false)

const patientOptions = computed<SwitchablePatient[]>(() => {
  const seen = new Set<string>()
  const list: SwitchablePatient[] = []
  for (const a of admissions.value) {
    if (a.admissionNo && !seen.has(a.admissionNo) && docs.value.some((d) => d.admissionNo === a.admissionNo)) {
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

const patientDocs = computed(() =>
  selectedAdmissionNo.value
    ? docs.value.filter((d) => d.admissionNo === selectedAdmissionNo.value)
    : docs.value,
)

const activeDoc = computed(() => patientDocs.value.find((d) => d.id === selectedDocId.value) || null)
const isReadonly = computed(() => activeDoc.value?.status === 'SIGNED' || activeDoc.value?.status === 'ARCHIVED')
const unresolvedConflicts = computed(() => (activeDoc.value?.conflicts || []).filter((c) => !c.resolved))
const requiredCount = computed(() => (activeDoc.value?.sections || []).filter((s) => s.required).length)
const filledRequiredCount = computed(() =>
  (activeDoc.value?.sections || []).filter((s) => s.required && s.content.trim().length > 0).length,
)
const completionPercent = computed(() => {
  if (!requiredCount.value) return 100
  return Math.round((filledRequiredCount.value / requiredCount.value) * 100)
})
const aiSectionCount = computed(() => (activeDoc.value?.sections || []).filter((s) => s.aiAssisted).length)
const emrRagTrace = computed(() => {
  const d = activeDoc.value
  if (!d) return runHierarchicalRag('')
  const conflictText = unresolvedConflicts.value.map((c) => `${c.wrongText} ${c.actualFact}`).join(' ')
  return runHierarchicalRag(`${d.title} ${ctx.diagnosis} ${ctx.allergies.join(' ')} ${conflictText}`, { topK: 2 })
})

function stageLabel(s: EmrReviewStage) {
  return {
    RESIDENT_DRAFT: '住院医草稿',
    ATTENDING_REVIEW: '待主治审签',
    SIGNED: '已审签只读',
    ARCHIVED: '已归档',
    RETURNED_QC: '质控退回整改',
  }[s]
}

function selectDoc(id: string) {
  selectedDocId.value = id
  editorStore.setLocked(Boolean(isReadonly.value))
}

function onPatientChange(admNo: string) {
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
  const firstDoc = docs.value.find((d) => d.admissionNo === admNo)
  selectedDocId.value = firstDoc?.id || ''
  editorStore.setLocked(Boolean(isReadonly.value))
}

watch(
  () => ctx.admissionNo,
  (nextAdm) => {
    if (nextAdm && nextAdm !== selectedAdmissionNo.value && docs.value.some((d) => d.admissionNo === nextAdm)) {
      selectedAdmissionNo.value = nextAdm
      const firstDoc = docs.value.find((d) => d.admissionNo === nextAdm)
      selectedDocId.value = firstDoc?.id || ''
      editorStore.setLocked(Boolean(isReadonly.value))
    }
  },
)

async function load() {
  const [docList, admList] = await Promise.all([api.getEmrDocs(), api.getAdmissions()])
  docs.value = docList
  admissions.value = admList
  if (ctx.admissionNo && docList.some((d) => d.admissionNo === ctx.admissionNo)) {
    selectedAdmissionNo.value = ctx.admissionNo
  } else if (patientOptions.value.length) {
    selectedAdmissionNo.value = patientOptions.value[0].admissionNo
  }
  const firstDoc = docList.find((d) => d.admissionNo === selectedAdmissionNo.value)
  if (firstDoc) selectedDocId.value = firstDoc.id
  editorStore.setLocked(Boolean(isReadonly.value))
}

function replaceDoc(updated: EmrDocument) {
  const idx = docs.value.findIndex((d) => d.id === updated.id)
  if (idx >= 0) docs.value[idx] = updated
  editorStore.setLocked(updated.status === 'SIGNED' || updated.status === 'ARCHIVED')
}

async function fixConflict(cf: CrossSourceConflict) {
  if (!activeDoc.value) return
  const sec = activeDoc.value.sections.find((s) => s.key === cf.sectionKey)
  if (sec) sec.content = sec.content.replace(cf.wrongText, cf.suggestedFix)
  cf.resolved = true
  const saved = await api.saveEmrDoc(activeDoc.value)
  replaceDoc(saved)
  ElMessage.success('已替换为护理实测数据并重新通过证据校验，现在可提交审签')
}

async function handleSave() {
  if (!activeDoc.value) return
  const saved = await api.saveEmrDoc(activeDoc.value)
  replaceDoc(saved)
  ElMessage.success(`已保存为不可变版本 v${saved.version}`)
}

async function handleSubmitReview() {
  if (!activeDoc.value) return
  try {
    const res = await api.submitEmrReview(activeDoc.value.id)
    replaceDoc(res)
    ElMessage.success('已提交主治医师审签队列')
  } catch (e: any) {
    ElMessage.error(e.message)
  }
}

async function handleSign() {
  if (!activeDoc.value) return
  try {
    const signed = await api.signEmrDoc(activeDoc.value.id, auth.user.name)
    replaceDoc(signed)
    ElMessage.success('主治审签完成，病历已锁定为只读')
  } catch (e: any) {
    ElMessage.error(e.message)
  }
}

async function simulateQcReturn() {
  if (!activeDoc.value) return
  const res = await api.qcReturnEmrDoc(activeDoc.value.id, '质控科抽检：请补充高钾血症危急值复查趋势与处置疗效评估。')
  replaceDoc(res)
  ElMessage.warning('已模拟质控退回，旧归档标记为 SUPERSEDED，请修订后重新审签归档')
}

function openArchiveModal() {
  ai.issueConfirmToken()
  archiveVisible.value = true
}

async function confirmArchive() {
  if (!activeDoc.value) return
  try {
    const { doc } = await api.archiveEmrDoc(activeDoc.value.id, ai.confirmToken, auth.user.name)
    replaceDoc(doc)
    archiveVisible.value = false
    ElMessage.success(`归档成功，归档号：${doc.archiveNo}`)
  } catch (e: any) {
    archiveVisible.value = false
    ElMessage.error(e.message)
  }
}

function escapeHtml(text: string) {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/\n/g, '<br/>')
}

function triggerDownload(content: string, filename: string, mime: string) {
  const blob = new Blob([content], { type: mime })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  URL.revokeObjectURL(url)
}

function buildPrintableHtml(doc: EmrDocument) {
  const exportedAt = new Date().toLocaleString('zh-CN')
  const allergiesText = ctx.allergies.length ? ctx.allergies.join('、') : '无'
  const sectionsHtml = doc.sections
    .map(
      (s) => `
      <div style="margin-bottom: 14px;">
        <div style="font-weight: 700; font-size: 13px; color: #111827; margin-bottom: 4px; border-left: 3px solid #0f766e; padding-left: 8px;">
          ${escapeHtml(s.label)}${s.aiAssisted ? ' <span style="font-size:11px;color:#0f766e;font-weight:400;">[AI辅助起草]</span>' : ''}
        </div>
        <div style="font-size: 13px; line-height: 1.75; color: #1f2937; padding-left: 11px;">
          ${s.content ? escapeHtml(s.content) : '<span style="color:#9ca3af;">（未填写）</span>'}
        </div>
      </div>`,
    )
    .join('')

  const signHtml = doc.signedAt
    ? `<div style="margin-top: 20px; padding-top: 10px; border-top: 1px solid #d1d5db; font-size: 12px; color: #374151;">
        <div><strong>电子签名：</strong>${escapeHtml(doc.signedBy || '')}　　<strong>签署时间：</strong>${escapeHtml(doc.signedAt)}</div>
        ${doc.contentHash ? `<div><strong>内容哈希：</strong>${escapeHtml(doc.contentHash)}</div>` : ''}
        ${doc.archiveNo ? `<div><strong>归档编号：</strong>${escapeHtml(doc.archiveNo)}</div>` : ''}
      </div>`
    : `<div style="margin-top: 20px; padding-top: 10px; border-top: 1px dashed #d1d5db; font-size: 12px; color: #6b7280;">
        当前状态：${escapeHtml(stageLabel(doc.reviewStage))}（尚未完成主治审签锁定）
      </div>`

  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <title>${escapeHtml(doc.title)}_${escapeHtml(ctx.patientName)}_v${doc.version}</title>
  <style>
    body { font-family: "Microsoft YaHei", "PingFang SC", sans-serif; margin: 28px 36px; color: #111827; }
    .meta { display: flex; flex-wrap: wrap; gap: 10px 20px; padding: 10px 12px; background: #f3f4f6; border: 1px solid #e5e7eb; border-radius: 6px; font-size: 12px; margin: 12px 0 18px; }
    .foot { margin-top: 24px; font-size: 11px; color: #9ca3af; text-align: right; }
    @media print { body { margin: 16mm; } }
  </style>
</head>
<body>
  <h2 style="margin: 0 0 4px; text-align: center; font-size: 20px;">住院病历文书 · ${escapeHtml(doc.title)}</h2>
  <div style="text-align: center; font-size: 12px; color: #6b7280;">${escapeHtml(ctx.wardName)} · 版本 v${doc.version} · 状态：${escapeHtml(stageLabel(doc.reviewStage))}</div>
  <div class="meta">
    <span><strong>患者：</strong>${escapeHtml(ctx.patientName)}</span>
    <span><strong>住院号：</strong>${escapeHtml(doc.admissionNo)}</span>
    <span><strong>床位：</strong>${escapeHtml(ctx.bedCode)}</span>
    <span><strong>诊断：</strong>${escapeHtml(ctx.diagnosis)}</span>
    <span><strong>过敏史：</strong>${escapeHtml(allergiesText)}</span>
  </div>
  ${sectionsHtml}
  ${signHtml}
  <div class="foot">导出时间：${escapeHtml(exportedAt)} · 导出人：${escapeHtml(auth.user.name)}</div>
</body>
</html>`
}

function handleExport(cmd: string) {
  const doc = activeDoc.value
  if (!doc) return
  const baseName = `${ctx.patientName}_${doc.admissionNo}_${doc.title}_v${doc.version}`

  if (cmd === 'doc') {
    const html = `\uFEFF${buildPrintableHtml(doc)}`
    triggerDownload(html, `${baseName}.doc`, 'application/msword;charset=utf-8')
    ElMessage.success(`已导出 Word 文档：${baseName}.doc`)
    return
  }

  if (cmd === 'md') {
    const allergiesText = ctx.allergies.length ? ctx.allergies.join('、') : '无'
    const lines = [
      `# ${doc.title}（v${doc.version}）`,
      '',
      `- **患者**：${ctx.patientName}`,
      `- **住院号**：${doc.admissionNo}`,
      `- **病区 / 床位**：${ctx.wardName} / ${ctx.bedCode}`,
      `- **诊断**：${ctx.diagnosis}`,
      `- **过敏史**：${allergiesText}`,
      `- **状态**：${stageLabel(doc.reviewStage)}`,
      '',
      ...doc.sections.flatMap((s) => [
        `## ${s.label}${s.aiAssisted ? '（AI 辅助）' : ''}`,
        '',
        s.content || '（未填写）',
        '',
      ]),
    ]
    if (doc.signedAt) {
      lines.push('---', '', `- **电子签名**：${doc.signedBy || ''}（${doc.signedAt}）`)
      if (doc.contentHash) lines.push(`- **哈希**：\`${doc.contentHash}\``)
      if (doc.archiveNo) lines.push(`- **归档号**：\`${doc.archiveNo}\``)
    }
    triggerDownload(lines.join('\n'), `${baseName}.md`, 'text/markdown;charset=utf-8')
    ElMessage.success(`已导出 Markdown：${baseName}.md`)
    return
  }

  if (cmd === 'json') {
    const payload = {
      exportedAt: new Date().toISOString(),
      exportedBy: auth.user.name,
      patient: {
        admissionNo: doc.admissionNo,
        patientName: ctx.patientName,
        wardName: ctx.wardName,
        bedCode: ctx.bedCode,
        diagnosis: ctx.diagnosis,
        allergies: ctx.allergies,
      },
      document: doc,
    }
    triggerDownload(JSON.stringify(payload, null, 2), `${baseName}.json`, 'application/json;charset=utf-8')
    ElMessage.success(`已导出 JSON：${baseName}.json`)
    return
  }

  if (cmd === 'print') {
    const win = window.open('', '_blank', 'width=900,height=720')
    if (!win) {
      ElMessage.warning('浏览器拦截了弹出窗口，请允许弹窗后重试打印/导出 PDF')
      return
    }
    win.document.open()
    win.document.write(buildPrintableHtml(doc))
    win.document.close()
    win.focus()
    setTimeout(() => win.print(), 250)
  }
}

onMounted(load)
</script>

<style scoped>
.emr-workspace { display: grid; grid-template-columns: 230px minmax(0, 1.4fr) minmax(280px, 0.9fr); gap: 16px; align-items: start; }
@media (max-width: 1200px) { .emr-workspace { grid-template-columns: 1fr; } }
.qc-sidebar { margin-bottom: 0; }
.patient-switcher { padding: 10px 10px 0; }
.qc-list { padding: 10px; display: grid; gap: 8px; }
.qc-item {
  text-align: left;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface);
  display: grid;
  gap: 3px;
}
.qc-item.active { border-color: var(--accent); background: var(--accent-light); }
.qc-head { display: flex; justify-content: space-between; align-items: center; font-size: 13px; }
.qc-rule { font-size: 11px; color: var(--muted); }
.qc-foot { display: flex; justify-content: space-between; font-size: 11px; margin-top: 2px; }
.qc-dot { width: 8px; height: 8px; border-radius: 50%; }
.dot-ON_TIME { background: var(--success); }
.dot-WARNING { background: var(--warning); }
.dot-OVERDUE { background: var(--danger); }
.txt-ON_TIME { color: var(--success); }
.txt-WARNING { color: var(--warning); }
.txt-OVERDUE { color: var(--danger); font-weight: 700; }
.conflict-box {
  margin-bottom: 12px;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid color-mix(in oklch, var(--danger) 40%, var(--border));
  background: color-mix(in oklch, var(--danger) 6%, var(--surface));
}
.identity-box {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px dashed var(--border);
  background: var(--bg);
  font-size: 12px;
  margin-bottom: 14px;
}
.section-item { margin-bottom: 12px; }
.sec-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 5px; }
.sec-head label { font-weight: 600; font-size: 13px; }
.sign-box {
  margin-top: 12px;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: color-mix(in oklch, var(--success) 6%, var(--surface));
  font-size: 12px;
  display: grid;
  gap: 4px;
}
.tool-preview { padding: 12px; border-radius: 8px; background: var(--bg); border: 1px solid var(--border); font-size: 12px; display: grid; gap: 4px; }

.doc-qc-card,
.sign-flow-card {
  margin-top: 12px;
  padding: 11px 12px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
}
.qc-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  color: var(--fg);
  margin-bottom: 6px;
}
.qc-track {
  height: 7px;
  border-radius: 999px;
  background: color-mix(in oklch, var(--border) 75%, var(--bg));
  overflow: hidden;
}
.qc-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
  transition: width 0.25s ease;
}
.qc-fill.fill-warn { background: var(--warning); }
.qc-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}
.qc-pill {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--bg);
  border: 1px solid var(--border);
  color: var(--muted);
}
.flow-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--fg);
  margin-bottom: 10px;
}
.flow-steps {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
}
.f-step {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  color: var(--muted);
  white-space: nowrap;
}
.f-dot {
  width: 20px;
  height: 20px;
  border-radius: 50%;
  border: 1.5px solid var(--border);
  background: var(--bg);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 700;
}
.f-step.done { color: var(--fg); }
.f-step.done .f-dot {
  border-color: var(--accent);
  background: var(--accent);
  color: #fff;
}
.f-step.current { color: var(--warning); font-weight: 600; }
.f-step.current .f-dot {
  border-color: var(--warning);
  background: var(--warning-soft);
  color: var(--warning);
}
.f-line {
  flex: 1;
  height: 2px;
  background: var(--border);
  margin-bottom: 16px;
}
.f-line.active { background: var(--accent); }
.guard-footer-note {
  margin-top: 12px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--bg);
  border: 1px dashed var(--border);
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--muted);
}
</style>
