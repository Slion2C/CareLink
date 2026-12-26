<script setup lang="ts">
import type { BedBoardViewCtx } from '@/components/beds/bedBoardViewContext'

const props = defineProps<{ ctx: BedBoardViewCtx }>()
const {
  transferRecOpen,
  transferRecommendation,
  selectedWard,
  selectedBed,
  formatDailyFee,
  transferEngineLabel,
  fmtDateTime,
  preferCostEfficient,
  transferRecLoading,
  fetchTransferRecommend,
  transferRecError,
  selectedCandidateBedId,
  pickCandidate,
  transferScopeLabel,
  labelOf,
  formatFeeDelta,
  expandedDoctorBedId,
  selectedDoctorId,
  doctorTitleLabel,
  transferRecReason,
  selectedCandidate,
  addBedKeyOf,
  selectedAddBedKey,
  isAddBedOptionDisabled,
  canApproveOverflowBed,
  optionFeeText,
  addBedOptionDisabledHint,
  selectedAddBedOption,
  addBedCode,
  addBedReason,
  addBedDailyFee,
  addBedFeeHint,
  canExecuteAddBed,
  executeAddBedTransfer,
  canConfirmTransfer,
  confirmTransferCandidate,
  board,
  toggleDoctorCandidates,
} = props.ctx
</script>

<template>
    <el-dialog v-model="transferRecOpen" class="bed-board-modal transfer-rec-dialog" title="调配建议" width="min(920px, 94vw)">
      <div class="transfer-rec-head">
        <div class="transfer-rec-current">
          <span>当前病区：{{ transferRecommendation?.currentWardName || selectedWard?.wardName || '—' }}</span>
          <span>当前日费：{{ formatDailyFee(transferRecommendation?.currentDailyFee ?? selectedBed?.dailyFee) }}</span>
          <span v-if="transferRecommendation && transferRecommendation.engine !== 'NONE'">排序来源：{{ transferEngineLabel(transferRecommendation.engine) }}</span>
          <span v-if="transferRecommendation?.expiresAt">建议有效期至 {{ fmtDateTime(transferRecommendation.expiresAt) }}</span>
        </div>
        <label class="cost-switch">
          <span>费用优先</span>
          <el-switch v-model="preferCostEfficient" :disabled="transferRecLoading" @change="fetchTransferRecommend" />
        </label>
      </div>
      <p v-if="transferRecLoading" class="hint">正在生成调配建议，请稍候…</p>
      <el-alert
        v-else-if="transferRecError"
        type="error"
        show-icon
        :closable="false"
        :title="`调配建议获取失败：${transferRecError}`"
      >
        <template #default>
          <el-button size="small" @click="fetchTransferRecommend">重试</el-button>
        </template>
      </el-alert>
      <template v-else-if="transferRecommendation">
        <div v-if="transferRecommendation.candidates.length" class="candidate-list">
          <article
            v-for="candidate in transferRecommendation.candidates"
            :key="candidate.bedId"
            class="candidate-card"
            :class="{ active: selectedCandidateBedId === candidate.bedId }"
            @click="pickCandidate(candidate)"
          >
            <div class="candidate-top">
              <span class="candidate-rank">推荐 {{ candidate.rank }}</span>
              <strong>{{ candidate.bedCode }} 床 · {{ candidate.wardName }} · {{ candidate.roomNo }} 房</strong>
              <el-tag size="small" :type="candidate.sameWard ? 'success' : candidate.sameDepartment ? 'primary' : 'warning'">
                {{ transferScopeLabel(candidate) }}
              </el-tag>
              <el-tag v-if="candidate.requiresChiefApproval" size="small" type="danger">超限需主任医师审批</el-tag>
              <el-radio
                :model-value="selectedCandidateBedId"
                :value="candidate.bedId"
                class="candidate-radio"
                @change="pickCandidate(candidate)"
              >选中</el-radio>
            </div>
            <p class="candidate-meta">
              {{ candidate.roomType ? labelOf(candidate.roomType) : '标准房型' }}
              · 日费 {{ formatDailyFee(candidate.estimatedDailyFee) }}
              · <span :class="`fee-delta fee-${formatFeeDelta(candidate, transferRecommendation.currentDailyFee).tone}`">
                {{ formatFeeDelta(candidate, transferRecommendation.currentDailyFee).text }}
              </span>
            </p>
            <ul v-if="candidate.reasons?.length" class="candidate-reasons">
              <li v-for="reason in candidate.reasons" :key="reason">{{ reason }}</li>
            </ul>
            <div class="doctor-area" @click.stop>
              <el-button size="small" link type="primary" @click="toggleDoctorCandidates(candidate)">
                {{ expandedDoctorBedId === candidate.bedId ? '收起目标责任医生' : '选择目标责任医生（可选）' }}
              </el-button>
              <span v-if="selectedCandidateBedId === candidate.bedId && selectedDoctorId" class="hint">
                已选转交医生
              </span>
              <div v-if="expandedDoctorBedId === candidate.bedId" class="doctor-list">
                <el-radio-group v-model="selectedDoctorId" class="doctor-radio-group">
                  <el-radio value="">不转交（保留现责任医生）</el-radio>
                  <el-radio
                    v-for="doctor in candidate.doctorCandidates"
                    :key="doctor.doctorId"
                    :value="doctor.doctorId"
                    class="doctor-option"
                  >
                    <span class="doctor-main">
                      {{ doctor.doctorName }} · {{ doctorTitleLabel(doctor.title) }}
                      · 在管患者 {{ doctor.activePatientCount ?? '—' }} 人
                    </span>
                    <span v-if="doctor.specialtyMatch?.length" class="doctor-sub">
                      专科匹配：{{ doctor.specialtyMatch.join('、') }}
                    </span>
                    <span v-if="doctor.reasons?.length" class="doctor-sub">{{ doctor.reasons.join('；') }}</span>
                  </el-radio>
                </el-radio-group>
                <p v-if="!candidate.doctorCandidates?.length" class="hint">该病区暂无推荐医生，可不转交直接调配。</p>
              </div>
            </div>
          </article>
        </div>
        <el-alert
          v-else
          type="warning"
          show-icon
          :closable="false"
          title="暂无可调配的空床，可考虑下方加床方案"
        />
        <div class="transfer-reason">
          <label class="hint">调配原因（必填）</label>
          <el-input v-model="transferRecReason" placeholder="请填写调配原因，如：病情需要转入专科病区" />
          <p v-if="selectedCandidate && !transferRecReason.trim()" class="hint warning-text">
            填写调配原因后可确认调配
          </p>
        </div>
        <section class="add-bed-section">
          <h4>加床方案</h4>
          <template v-if="transferRecommendation.addBedOptions.length">
            <div class="candidate-list">
              <article
                v-for="option in transferRecommendation.addBedOptions"
                :key="addBedKeyOf(option)"
                class="candidate-card add-bed-card"
                :class="{
                  active: selectedAddBedKey === addBedKeyOf(option),
                  disabled: isAddBedOptionDisabled(option, canApproveOverflowBed),
                }"
                @click="!isAddBedOptionDisabled(option, canApproveOverflowBed) && (selectedAddBedKey = addBedKeyOf(option))"
              >
                <div class="candidate-top">
                  <strong>{{ option.wardName }} · {{ option.roomNo }} 房</strong>
                  <el-tag size="small" :type="option.canAdd ? 'success' : 'info'">
                    {{ option.canAdd ? '可加床' : '不可加床' }}
                  </el-tag>
                  <el-tag v-if="option.requiresChiefApproval" size="small" type="danger">超上限需主任医师审批</el-tag>
                </div>
                <p v-if="option.reason" class="candidate-meta">{{ option.reason }}</p>
                <p v-if="optionFeeText(option)" class="candidate-meta">{{ optionFeeText(option) }}</p>
                <p v-if="addBedOptionDisabledHint(option, canApproveOverflowBed)" class="hint warning-text">
                  {{ addBedOptionDisabledHint(option, canApproveOverflowBed) }}
                </p>
              </article>
            </div>
            <div v-if="selectedAddBedOption" class="add-bed-form">
              <el-input v-model="addBedCode" placeholder="新加床位号（必填）" />
              <el-input v-model="addBedReason" placeholder="加床原因（必填）" />
              <el-input-number
                v-model="addBedDailyFee"
                :min="0"
                :precision="2"
                :controls="false"
                placeholder="加床日费（元/日，可空）"
                style="width: 100%"
              />
              <p class="hint">{{ addBedFeeHint }}</p>
              <el-button
                type="primary"
                plain
                :loading="board.saving.value"
                :disabled="!canExecuteAddBed"
                @click="executeAddBedTransfer"
              >创建临时床并转入</el-button>
            </div>
          </template>
          <p v-else class="hint">暂无可加床的病房。</p>
        </section>
      </template>
      <template #footer>
        <div class="transfer-rec-footer">
          <span class="hint audit-hint">本次调配将记录推荐编号与操作人，调配原因与目标床位一并留痕。</span>
          <span class="footer-actions">
            <el-button @click="transferRecOpen = false">取消</el-button>
            <el-button
              type="primary"
              :loading="board.saving.value"
              :disabled="!canConfirmTransfer"
              @click="confirmTransferCandidate"
            >确认调配</el-button>
          </span>
        </div>
      </template>
    </el-dialog>
</template>
