<script setup lang="ts">
import type { WorkbenchHomeCtx } from '@/components/workbench/workbenchHomeContext'
import { bedAssignmentTypeLabel } from '@/utils/labels'

const props = defineProps<{ ctx: WorkbenchHomeCtx }>()
const {
  drawerOpen,
  workbench,
  tagTypeOf,
  formatEncounterStatus,
  displayName,
  detailBed,
  formatAdmissionType,
  navEmr,
  navOrders,
  navBeds,
  navigateWithEncounter,
  router,
  detailTab,
  fmtDateTime,
  formatBedDisplay,
  bedMap,
  wardMap,
  labelOf,
  canAcceptDoctor,
  acceptDoctor,
  canConfirmDoctor,
  confirmDoctor,
  canRejectDoctor,
  rejectDoctor,
  pickCandidate,
  canAdmit,
  attendingDoctorId,
  doctorOptions,
  residentDoctorId,
  careLevelId,
  careLevels,
  admit,
  canTransferOrReissue,
  transferBedId,
  availableBedOptions,
  transferReason,
  transfer,
  reissueReason,
  reissue,
  canRecommendDoctor,
  canAssignDoctor,
  assignDoctorId,
  assignRole,
  specialtyCode,
  SPECIALTY_OPTIONS,
  includeWorkload,
  recommend,
  assignDoctor,
} = props.ctx
</script>

<template>
    <el-drawer v-model="drawerOpen" class="workbench-detail-drawer" title="住院详情" size="620px">
      <template v-if="workbench.detail.value">
        <section class="detail-summary-card">
          <div class="detail-summary-head">
            <div>
              <span class="eyebrow">INPATIENT DETAIL</span>
              <h3 class="calm-mono">{{ workbench.detail.value.inpatientNo }}</h3>
            </div>
            <el-tag
              size="small"
              :type="tagTypeOf(formatEncounterStatus(workbench.detail.value.status).tone)"
            >{{ formatEncounterStatus(workbench.detail.value.status).label }}</el-tag>
          </div>
          <p class="detail-line">
            {{ displayName(workbench.detail.value.patientName) }} · 患者编号 {{ workbench.detail.value.patientId }} ·
            {{ detailBed?.bedLabel || '未分床' }}
            <template v-if="detailBed?.wardLabel"> · {{ detailBed.wardLabel }}</template>
            <template v-if="formatAdmissionType(workbench.detail.value.admissionType)">
              · {{ formatAdmissionType(workbench.detail.value.admissionType) }}
            </template>
          </p>
          <p class="detail-line">
            诊断 {{ workbench.summary.value?.currentDiagnosis?.join('、')
              || workbench.detail.value.admissionDiagnosisName || '—' }}
          </p>
          <div class="detail-quick-actions">
            <el-button v-if="navEmr" size="small" @click="navigateWithEncounter(workbench.detail.value, 'emr')">病历</el-button>
            <el-button v-if="navOrders" size="small" @click="navigateWithEncounter(workbench.detail.value, 'orders')">医嘱</el-button>
            <el-button v-if="navBeds" size="small" @click="router.push('/beds')">床位图</el-button>
          </div>
        </section>

        <el-tabs v-model="detailTab">
          <el-tab-pane label="诊疗时间轴" name="timeline">
            <div v-if="workbench.timeline.value.length" class="timeline-list">
              <div
                v-for="item in workbench.timeline.value"
                :key="item.eventId"
                class="timeline-row"
              >
                <span class="timeline-dot" aria-hidden="true"></span>
                <div>
                  <div class="timeline-title">{{ item.title }}</div>
                  <div class="timeline-meta calm-mono">{{ fmtDateTime(item.occurredAt) }}</div>
                  <div v-if="item.summary" class="timeline-summary">{{ item.summary }}</div>
                </div>
              </div>
            </div>
            <div v-else class="detail-empty">暂无诊疗时间轴记录</div>
          </el-tab-pane>

          <el-tab-pane label="床位与医生团队" name="team">
            <div class="detail-section-block">
              <h4>床位历史</h4>
              <div v-if="workbench.bedHistory.value.length" class="bed-history-list">
                <div
                  v-for="item in workbench.bedHistory.value"
                  :key="item.assignmentId"
                  class="bed-history-row"
                >
                  <span class="bed-badge calm-mono">
                    {{ formatBedDisplay(item.bedId, item.wardId, bedMap, wardMap).bedLabel }}
                  </span>
                  <span>{{ bedAssignmentTypeLabel(item.assignmentType) }} · {{ labelOf(item.status) }}</span>
                </div>
              </div>
              <div v-else class="detail-empty">暂无床位变更记录</div>
            </div>

            <div class="detail-section-block">
              <h4>责任医生与住院医师</h4>
              <div v-if="workbench.doctorAssignments.value.length" class="doctor-list">
                <div
                  v-for="item in workbench.doctorAssignments.value"
                  :key="item.assignmentId"
                  class="doctor-row"
                >
                  <span>
                    <strong>{{ item.doctorName || '医生' }}</strong>
                    <small>{{ labelOf(item.role) }} · {{ item.status === 'PENDING' ? '待主任确认' : labelOf(item.status) }}</small>
                    <small v-if="item.rejectReason">拒接原因：{{ item.rejectReason }}</small>
                  </span>
                  <el-button
                    v-if="canAcceptDoctor && item.status === 'ACTIVE'"
                    link
                    type="primary"
                    size="small"
                    :loading="workbench.saving.value"
                    :disabled="workbench.saving.value"
                    @click="acceptDoctor(item.assignmentId, item.version)"
                  >接诊</el-button>
                  <el-button
                    v-if="canConfirmDoctor && item.status === 'PENDING'"
                    link
                    type="primary"
                    size="small"
                    :loading="workbench.saving.value"
                    :disabled="workbench.saving.value"
                    @click="confirmDoctor(item.assignmentId, item.version)"
                  >确认生效</el-button>
                  <el-button
                    v-if="canRejectDoctor && item.status === 'PENDING'"
                    link
                    type="danger"
                    size="small"
                    :loading="workbench.saving.value"
                    :disabled="workbench.saving.value"
                    @click="rejectDoctor(item.assignmentId, item.version)"
                  >拒接</el-button>
                </div>
              </div>
              <div v-else class="detail-empty">暂未分派医生团队</div>
            </div>

            <div v-if="workbench.recommendation.value" class="detail-section-block candidates">
              <h4>推荐医生</h4>
              <button
                v-for="candidate in workbench.recommendation.value.candidates"
                :key="candidate.doctorId"
                type="button"
                class="candidate"
                @click="pickCandidate(candidate)"
              >
                <strong>#{{ candidate.rank }} {{ candidate.doctorName || '医生' }}</strong>
                <span>在管 {{ candidate.activePatientCount ?? '—' }} · 评分 {{ candidate.score }}</span>
                <small>{{ candidate.reasons.join('；') }}</small>
              </button>
            </div>
          </el-tab-pane>

          <el-tab-pane label="住院流转操作" name="actions">
            <div class="actions">
              <template v-if="canAdmit">
                <h4>正式入院</h4>
                <el-select v-model="attendingDoctorId" filterable clearable placeholder="选择责任医生">
                  <el-option v-for="item in doctorOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <el-select v-model="residentDoctorId" filterable clearable placeholder="选择住院医生">
                  <el-option v-for="item in doctorOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <el-select v-model="careLevelId" filterable clearable placeholder="选择护理级别">
                  <el-option v-for="item in careLevels" :key="item.careLevelId" :label="item.levelName" :value="String(item.careLevelId)" />
                </el-select>
                <el-button
                  type="primary"
                  :loading="workbench.saving.value"
                  :disabled="workbench.saving.value"
                  @click="admit"
                >正式入院</el-button>
              </template>
              <template v-if="canTransferOrReissue">
                <h4>转床与重发</h4>
                <el-select v-model="transferBedId" filterable placeholder="选择目标空床">
                  <el-option v-for="item in availableBedOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <p v-if="availableBedOptions.length === 0" class="hint">当前可见病区暂无空床</p>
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
                <h4>医生团队</h4>
                <el-select v-model="assignDoctorId" filterable placeholder="选择医生（可先推荐）">
                  <el-option v-for="item in doctorOptions" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
                <el-select v-model="assignRole">
                  <el-option label="责任医生" value="ATTENDING" />
                  <el-option label="住院医生" value="RESIDENT" />
                </el-select>
              </template>
              <template v-if="canRecommendDoctor">
                <el-select v-model="specialtyCode" filterable clearable placeholder="专科（可空）">
                  <el-option v-for="item in SPECIALTY_OPTIONS" :key="item.value" :label="item.label" :value="item.value" />
                </el-select>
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
          </el-tab-pane>
        </el-tabs>
      </template>
    </el-drawer>
</template>
