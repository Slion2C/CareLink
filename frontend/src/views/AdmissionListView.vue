<script setup lang="ts">
import { displayName, fmtDateTime, labelOf, nameWithId, recommendationEngineLabel } from '@/utils/labels'
import { doctorTitleLabel } from '@/components/beds/transferRecommendation'
import AppShell from '@/components/AppShell.vue'
import { canCancelAdmissionStatus } from '@/composables/useRolePermissions'
import AdmissionCreateDialog from '@/components/admission/AdmissionCreateDialog.vue'
import { useAdmissionList } from '@/components/admission/useAdmissionList'
import './AdmissionListView.styles.scss'

// 重复住院守卫与名册提示：isDuplicateAdmissionMessage / ElMessageBox.alert(message, '不能重复收住院'
// showAdmissionError('保存失败') / showAdmissionError('提交失败') / showAdmissionError('接收失败')
// 隔离标签：labelOf(row.isolationType) / 本科室选项：'本科室'
// 住院医师表单字段：residentDoctorId / 候诊患者选择：queuePatientOptions / 创建草稿：createDraft
const state = useAdmissionList()
const {
  STATUS_LABELS, SOURCE_LABELS, flowOf, fmtTime, admissions, canCreateAdmission, canAcceptAdmission, canCancelAdmission, keyword, page, pageSize, acceptOpen, resultOpen, activeApplication,
  targetWardId, triageNote, selectedBedId, selectedDoctorId, selectedResidentDoctorId, accepted, isHeadNurse, recommendation, recommendationLoading, recommendationError, bedCandidates, doctorCandidates,
  residentDoctorCandidates, selectAttendingDoctor, temporaryBedOptions, bedFull, duplicateAdmissionError, canConfirmAccept, acceptDisabledHint, severityText, insuranceText, priorityText, isolationText,
  wardOptions, openCreate, reload, onPageChange, submit, refreshRecommendations, openAccept, onAcceptDialogClosed, confirmAccept, goBeds, goEmr, goBedBoard, reject, cancel,
} = state

const ctx = {
  ...state,
  displayName, fmtDateTime, labelOf, nameWithId, recommendationEngineLabel,
}
</script>

<template>
  <AppShell title="入院申请与接收">
    <div class="admission-page">
    <section class="section-card admission__context">
      <div class="admission__context-body">
        <div class="admission__context-main">
          <span class="eyebrow">ADMISSION INTAKE</span>
          <p class="scope-hint">
            {{ canAcceptAdmission
              ? (isHeadNurse
                ? '护士长：接收/拒收已提交申请，可按推荐预留床位并指派医生；无床位时可仅接收稍后分床。'
                : '主任医师：可按安置推荐确认接收（含超限临时加床二次审批）；拒收由护士长操作。')
              : '医生：新建并提交入院申请；接收与分床由护士长完成。' }}
          </p>
          <span class="admission__count calm-mono">共 {{ admissions.total.value }} 条申请</span>
        </div>
        <div class="toolbar">
          <el-input v-model="keyword" placeholder="申请号 / 诊断 / 理由" clearable @keyup.enter="reload(true)" />
          <el-button @click="reload(true)">搜索</el-button>
          <el-button v-if="canCreateAdmission" type="primary" @click="openCreate">新建申请</el-button>
        </div>
      </div>
    </section>
    <p v-if="admissions.errorMessage.value" class="error">{{ admissions.errorMessage.value }}</p>
    <section class="section-card admission__queue">
      <div class="section-title">
        <span>入院申请队列</span>
        <span class="calm-mono admission__badge">{{ admissions.total.value }}</span>
      </div>
    <el-table v-loading="admissions.loading.value" :data="admissions.applications.value" row-key="applicationId">
      <el-table-column type="expand">
        <template #default="{ row }">
          <div class="detail">
            <el-steps :active="flowOf(row).active" finish-status="success" align-center>
              <el-step
                v-for="step in flowOf(row).steps"
                :key="step.title"
                :title="step.title"
                :description="fmtTime(step.time)"
                :status="step.status"
              />
            </el-steps>
            <el-alert
              v-if="row.status === 'REJECTED'"
              type="error" show-icon :closable="false"
              :title="`已被拒收：${row.rejectReason || '未填写原因'}`"
            />
            <el-alert
              v-else-if="row.status === 'CANCELLED'"
              type="info" show-icon :closable="false"
              :title="`已取消：${row.cancelReason || '未填写原因'}`"
            />
            <el-descriptions :column="3" border size="small">
              <el-descriptions-item label="申请号">{{ row.applyNo }}</el-descriptions-item>
              <el-descriptions-item label="初步诊断">{{ row.preliminaryDiagnosisName || '—' }}</el-descriptions-item>
              <el-descriptions-item label="申请医生">{{ nameWithId(row.applicantDoctorName, row.applicantDoctorId) }}</el-descriptions-item>
              <el-descriptions-item label="入院理由" :span="3">{{ row.admissionReason }}</el-descriptions-item>
              <el-descriptions-item label="隔离">{{ isolationText(row) }}</el-descriptions-item>
              <el-descriptions-item label="绿色通道">{{ row.greenChannel ? '是' : '否' }}</el-descriptions-item>
              <el-descriptions-item label="更新时间">{{ fmtTime(row.updatedAt) }}</el-descriptions-item>
            </el-descriptions>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="患者" min-width="150">
        <template #default="{ row }">
          <div class="cell-stack">
            <span>{{ displayName(row.patientName) }}</span>
            <span class="hint">患者编号 {{ row.patientId }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="applyNo" label="申请号" min-width="160" />
      <el-table-column label="来源" width="120">
        <template #default="{ row }">{{ SOURCE_LABELS[row.sourceType] || labelOf(row.sourceType) }}</template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="120">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ADMITTED' ? 'success' : row.status === 'SUBMITTED' ? 'warning' : row.status === 'REJECTED' || row.status === 'CANCELLED' ? 'danger' : 'info'">{{ STATUS_LABELS[row.status] || labelOf(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="admissionReason" label="入院理由" min-width="180" />
      <el-table-column label="操作" width="280">
        <template #default="{ row }">
          <el-button
            v-if="row.status === 'DRAFT' && canCreateAdmission"
            link
            type="primary"
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="submit(row)"
          >提交申请</el-button>
          <el-button
            v-if="row.status === 'SUBMITTED' && canAcceptAdmission"
            link
            type="primary"
            :disabled="admissions.saving.value"
            @click="openAccept(row)"
          >接收</el-button>
          <el-button
            v-if="row.status === 'SUBMITTED' && isHeadNurse"
            link
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="reject(row)"
          >拒收</el-button>
          <el-button
            v-if="canCancelAdmission && canCancelAdmissionStatus(row.status)"
            link
            type="danger"
            :loading="admissions.saving.value"
            :disabled="admissions.saving.value"
            @click="cancel(row)"
          >取消</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination
      v-if="admissions.total.value > pageSize"
      class="admission__pagination"
      layout="total, prev, pager, next"
      :total="admissions.total.value"
      :page-size="pageSize"
      :current-page="page"
      @current-change="onPageChange"
    />
    </section>

    <AdmissionCreateDialog :ctx="ctx" />

    <el-dialog v-model="acceptOpen" class="admission-modal" title="接收入院申请" width="780px" @closed="onAcceptDialogClosed">
      <div v-if="activeApplication" class="accept-body">
        <el-descriptions title="申请摘要" :column="2" border size="small">
          <el-descriptions-item label="患者">{{ nameWithId(activeApplication.patientName, activeApplication.patientId) }}</el-descriptions-item>
          <el-descriptions-item label="申请号">{{ activeApplication.applyNo }}</el-descriptions-item>
          <el-descriptions-item label="初步诊断">{{ activeApplication.preliminaryDiagnosisName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="严重度">{{ severityText(activeApplication.severity) }}</el-descriptions-item>
          <el-descriptions-item label="医保类型">{{ insuranceText(activeApplication.insuranceType) }}</el-descriptions-item>
          <el-descriptions-item label="优先级">{{ priorityText(activeApplication.priority) }}</el-descriptions-item>
          <el-descriptions-item label="护理级别">{{ activeApplication.expectedCareLevelId ? nameWithId(activeApplication.expectedCareLevelName, activeApplication.expectedCareLevelId, '名称未记录') : '未指定' }}</el-descriptions-item>
          <el-descriptions-item label="隔离要求">{{ isolationText(activeApplication) }}</el-descriptions-item>
          <el-descriptions-item label="房型偏好">{{ activeApplication.preferredRoomTypeId ? nameWithId(activeApplication.preferredRoomTypeName, activeApplication.preferredRoomTypeId, '名称未记录') : '未指定' }}</el-descriptions-item>
          <el-descriptions-item label="拟收治科室">{{ nameWithId(activeApplication.targetDepartmentName, activeApplication.targetDepartmentId, '名称未记录') }}</el-descriptions-item>
          <el-descriptions-item label="入院理由" :span="2">{{ activeApplication.admissionReason || '—' }}</el-descriptions-item>
        </el-descriptions>

        <div class="recommend-section">
          <div class="recommend-head">
            <h4>安置推荐</h4>
            <el-button
              size="small"
              :loading="recommendationLoading"
              :disabled="recommendationLoading || admissions.saving.value"
              @click="refreshRecommendations"
            >刷新推荐</el-button>
          </div>
          <p v-if="recommendationLoading" class="hint">正在生成床位/医生推荐，请稍候…</p>
          <el-alert
            v-if="recommendationError"
            type="error"
            show-icon
            :closable="false"
            :title="duplicateAdmissionError || `推荐加载失败：${recommendationError}`"
          >
            <template #default>
              <el-button size="small" :loading="recommendationLoading" @click="refreshRecommendations">重试</el-button>
              <span v-if="isHeadNurse && !duplicateAdmissionError" class="hint"> 也可使用下方“仅接收，稍后分床”继续。</span>
            </template>
          </el-alert>
        </div>

        <template v-if="recommendation">
          <div class="recommend-head">
            <h4>推荐床位</h4>
            <span class="hint">排序来源 {{ recommendationEngineLabel(recommendation.engine) }} · 有效期至 {{ fmtTime(recommendation.expiresAt) }}</span>
          </div>
          <div v-if="bedCandidates.length" class="candidate-list">
            <button
              v-for="bed in bedCandidates"
              :key="bed.bedId"
              type="button"
              class="candidate-card bed-card"
              :class="{ active: selectedBedId === bed.bedId }"
              @click="selectedBedId = bed.bedId"
            >
              <span class="candidate-rank">#{{ bed.rank }}</span>
              <span class="candidate-main">
                <strong>{{ bed.wardName || '病区名称未记录' }} · {{ bed.roomNo }} 房 · {{ bed.bedCode }} 床</strong>
                <span class="candidate-meta">
                  {{ bed.roomType ? labelOf(bed.roomType) : '标准房型' }} · 预估日费 {{ bed.estimatedDailyFee != null ? `¥${Number(bed.estimatedDailyFee).toFixed(2)}` : '—' }} · 评分 {{ bed.score }}
                </span>
                <span class="candidate-reasons">{{ (bed.reasons || []).join('；') }}</span>
              </span>
            </button>
          </div>
          <el-alert v-else type="warning" show-icon :closable="false" :title="bedFull ? '本科室暂无可用床位' : '暂无可用推荐床位'">
            <template #default>
              <p class="hint">可前往床位看板创建临时加床，或使用“仅接收，稍后分床 / 仅指派医生”继续。</p>
              <p v-if="temporaryBedOptions?.allowed" class="hint">
                {{ temporaryBedOptions.overLimitRequiresChief
                  ? '临时加床已达/将超上限：需由主任医师审批并确认接收。'
                  : '允许临时加床：护士长可直接操作，超上限时需主任医师确认接收。' }}
              </p>
              <p v-else class="hint">当前科室病区暂无可用病房，无法新增临时加床，请联系管理员。</p>
              <el-button size="small" @click="goBedBoard">前往床位看板</el-button>
              <el-button size="small" :loading="recommendationLoading" @click="refreshRecommendations">刷新推荐</el-button>
            </template>
          </el-alert>

          <div class="recommend-head doctor-head">
            <h4>推荐医生</h4>
            <el-button v-if="selectedDoctorId" size="small" link type="primary" @click="selectedDoctorId = ''">清空选择</el-button>
          </div>
          <div v-if="doctorCandidates.length" class="candidate-list">
            <button
              v-for="doctor in doctorCandidates"
              :key="doctor.doctorId"
              type="button"
              class="candidate-card doctor-card"
              :class="{ active: selectedDoctorId === doctor.doctorId }"
              @click="selectAttendingDoctor(doctor.doctorId)"
            >
              <span class="candidate-rank">#{{ doctor.rank }}</span>
              <span class="candidate-main">
                <strong>{{ doctor.doctorName }} · {{ doctorTitleLabel(doctor.title) }}</strong>
                <span class="candidate-meta">
                  专科匹配：{{ (doctor.specialtyMatch || []).join('、') || '—' }} · 在管患者 {{ doctor.activePatientCount ?? '—' }} · 评分 {{ doctor.score }}
                </span>
                <span class="candidate-reasons">{{ (doctor.reasons || []).join('；') }}</span>
              </span>
            </button>
          </div>
          <p v-else class="hint">暂无推荐医生；可不指定医生直接接收，或稍后处理医生分配。</p>

          <div class="recommend-head doctor-head">
            <h4>住院医师</h4>
            <span class="hint">默认本科室住院医师首选，可改选；分床接收时同时指派</span>
          </div>
          <div v-if="residentDoctorCandidates.length" class="candidate-list">
            <button
              v-for="doctor in residentDoctorCandidates"
              :key="`resident-${doctor.doctorId}`"
              type="button"
              class="candidate-card resident-card"
              :class="{ active: selectedResidentDoctorId === doctor.doctorId }"
              :disabled="doctor.doctorId === selectedDoctorId"
              @click="selectedResidentDoctorId = doctor.doctorId"
            >
              <span class="candidate-rank">#{{ doctor.rank }}</span>
              <span class="candidate-main">
                <strong>{{ doctor.doctorName }} · 住院医师</strong>
                <span class="candidate-meta">
                  专科匹配：{{ (doctor.specialtyMatch || []).join('、') || '—' }} · 在管患者 {{ doctor.activePatientCount ?? '—' }} · 评分 {{ doctor.score }}
                  <template v-if="doctor.doctorId === selectedDoctorId"> · 已选为主治，不能兼任</template>
                </span>
                <span class="candidate-reasons">{{ (doctor.reasons || []).join('；') }}</span>
              </span>
            </button>
          </div>
          <p v-else class="hint">本科室暂无住院医师候选；接收后可稍后指派住院医师。</p>
        </template>

        <div class="accept-manual">
          <div>
            <label class="hint">拟收治病区（可选）</label>
            <el-select v-model="targetWardId" clearable filterable placeholder="无床位时可稍后分床" style="width: 100%">
              <el-option
                v-for="ward in wardOptions"
                :key="ward.wardId"
                :label="`${ward.wardName}（${ward.wardCode}）`"
                :value="String(ward.wardId)"
              />
            </el-select>
          </div>
          <div>
            <label class="hint">接收备注</label>
            <el-input v-model="triageNote" placeholder="可选，如：按推荐收治" />
          </div>
        </div>
        <p v-if="acceptDisabledHint" class="hint warning-text">{{ acceptDisabledHint }}</p>
      </div>
      <template #footer>
        <el-button @click="acceptOpen = false">取消</el-button>
        <el-button
          v-if="isHeadNurse"
          :loading="admissions.saving.value"
          :disabled="admissions.saving.value || recommendationLoading || !activeApplication || Boolean(duplicateAdmissionError)"
          @click="confirmAccept(true)"
        >仅接收，稍后分床</el-button>
        <el-button
          type="primary"
          :loading="admissions.saving.value"
          :disabled="!canConfirmAccept || admissions.saving.value"
          @click="confirmAccept(false)"
        >确认接收</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="resultOpen" class="admission-modal" title="已生成住院号" width="460px">
      <div class="result-summary">
        <div class="result-summary__row">
          <span class="result-summary__label">住院号</span>
          <span class="result-summary__value calm-mono">{{ accepted?.inpatientNo }}</span>
        </div>
        <div v-if="accepted?.bedLabel" class="result-summary__row">
          <span class="result-summary__label">已预约床位</span>
          <span class="result-summary__value">{{ accepted.bedLabel }}</span>
        </div>
        <div v-if="accepted?.doctorLabel" class="result-summary__row">
          <span class="result-summary__label">已指派医生</span>
          <span class="result-summary__value">{{ accepted.doctorLabel }}</span>
        </div>
        <div v-if="accepted?.residentLabel" class="result-summary__row">
          <span class="result-summary__label">已指派住院医师</span>
          <span class="result-summary__value">{{ accepted.residentLabel }}</span>
        </div>
      </div>
      <template #footer>
        <el-button @click="resultOpen = false">关闭</el-button>
        <el-button @click="goEmr">查看病历</el-button>
        <el-button type="primary" @click="goBeds">去床位看板</el-button>
      </template>
    </el-dialog>
    </div>
  </AppShell>
</template>

<style scoped>
.admission-page { min-width: 0; }
.admission-page :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.admission-page .calm-mono { font-variant-numeric: tabular-nums; }
.admission-page .section-card { border-radius: var(--radius-lg); }
@media (max-width: 860px) { .admission-page { min-width: 0; } }
@media (prefers-reduced-motion: reduce) { .admission-page * { transition-duration: 0.01ms !important; } }
</style>
