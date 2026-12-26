<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useCareAssessment } from '@/composables/useCareAssessment'
import {
  buildConfirmPayload,
  formatUnitPrice,
  initCandidateSelections,
  isRecommendationExpired,
  selectedCandidateCount,
  validateCandidateSelections,
  type CandidateSelection,
} from '@/components/nursing/careAssessment'
import {
  fmtDateTime,
  recommendationEngineLabel,
  serviceCategoryLabel,
} from '@/utils/labels'

/**
 * 按病情服务推荐抽屉（护理工作站与医生医嘱页共享）。
 * 打开时按当前选中患者生成推荐，确认后生成护理任务并通知父组件刷新。
 * 角色可见性由父组件入口控制（护士走护理评估面板，医生走医嘱页入口）。
 */
const props = defineProps<{ modelValue: boolean; encounterId: string }>()
const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  tasksCreated: [count: number]
}>()

const care = useCareAssessment()
const recommendError = ref('')
const selections = ref<CandidateSelection[]>([])
const chosenCount = computed(() => selectedCandidateCount(selections.value))
const recommendationExpired = computed(() =>
  isRecommendationExpired(care.recommendation.value?.expiresAt),
)

// 打开抽屉或打开期间切换患者时，重新为当前患者生成推荐，避免串患者。
watch(
  () => [props.modelValue, props.encounterId] as const,
  ([open, encounterId]) => {
    if (!open) return
    if (!encounterId) {
      recommendError.value = '请先选择患者'
      selections.value = []
      return
    }
    void generateRecommendation()
  },
)

async function generateRecommendation() {
  const encounterId = props.encounterId
  if (!encounterId) return
  care.selectPatient(encounterId)
  recommendError.value = ''
  selections.value = []
  try {
    const result = await care.generateRecommendation(encounterId)
    // 生成期间已切换患者或关闭抽屉时丢弃旧结果，等待新患者的生成。
    if (props.encounterId !== encounterId || !props.modelValue) return
    selections.value = initCandidateSelections(result.candidates)
  } catch {
    if (props.encounterId !== encounterId) return
    recommendError.value = care.errorMessage.value || '服务推荐生成失败'
    ElMessage.error(recommendError.value)
  }
}

async function confirmRecommendation() {
  const encounterId = props.encounterId
  const recommendation = care.recommendation.value
  if (!encounterId || !recommendation) return
  if (recommendationExpired.value) {
    ElMessage.warning('本次推荐已过期，请重新生成后再确认')
    return
  }
  const invalid = validateCandidateSelections(selections.value)
  if (invalid) {
    ElMessage.warning(invalid)
    return
  }
  recommendError.value = ''
  try {
    const result = await care.confirmRecommendation(
      encounterId,
      buildConfirmPayload(recommendation.recommendationId, selections.value),
    )
    selections.value = []
    emit('update:modelValue', false)
    ElMessage.success(`已生成 ${result.createdCount} 条护理任务`)
    emit('tasksCreated', result.createdCount)
  } catch {
    recommendError.value = care.errorMessage.value || '生成护理任务失败'
    ElMessage.error(recommendError.value)
  }
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="按病情服务推荐"
    size="560px"
    @update:model-value="(value: boolean) => emit('update:modelValue', value)"
  >
    <div v-loading="care.saving.value">
      <el-alert v-if="recommendError" :title="recommendError" type="error" show-icon class="recommend-drawer__alert" />
      <template v-if="care.recommendation.value">
        <p class="recommend-drawer__summary">
          <!-- 无候选时不显示排序来源，避免冒充规则排序 -->
          <el-tag
            v-if="care.recommendation.value.engine !== 'NONE' && care.recommendation.value.candidates.length > 0"
            size="small"
            type="success"
          >
            {{ recommendationEngineLabel(care.recommendation.value.engine) }}
          </el-tag>
          生成于 {{ fmtDateTime(care.recommendation.value.generatedAt) }}，
          有效期至 {{ fmtDateTime(care.recommendation.value.expiresAt) }}
          <el-tag v-if="recommendationExpired" size="small" type="danger">已过期，请重新生成</el-tag>
        </p>
        <el-empty
          v-if="selections.length === 0"
          description="暂无推荐服务，可稍后重新生成"
          :image-size="64"
        />
        <div
          v-for="item in selections"
          :key="item.candidate.serviceCode"
          class="candidate-card"
          :class="{ 'is-ignored': item.ignored, 'is-unchecked': !item.selected && !item.ignored }"
        >
          <div class="candidate-card__head">
            <el-checkbox v-model="item.selected" :disabled="item.ignored">
              <strong>{{ item.candidate.serviceName }}</strong>
            </el-checkbox>
            <span class="candidate-card__tags">
              <el-tag size="small">{{ serviceCategoryLabel(item.candidate.category) }}</el-tag>
              <span class="candidate-card__price">
                {{ formatUnitPrice(item.candidate.unitPrice, item.candidate.unit) }}
              </span>
            </span>
          </div>
          <ul v-if="item.candidate.reasons.length" class="candidate-card__reasons">
            <li v-for="reason in item.candidate.reasons" :key="reason">{{ reason }}</li>
          </ul>
          <div class="candidate-card__foot">
            <label>
              执行频次
              <el-input
                v-model="item.frequency"
                :disabled="item.ignored || !item.selected"
                placeholder="如 每日2次"
                style="width: 150px"
              />
            </label>
            <el-button v-if="!item.ignored" link type="warning" @click="item.ignored = true">
              忽略此项
            </el-button>
            <el-button v-else link type="primary" @click="item.ignored = false">
              恢复此项
            </el-button>
          </div>
        </div>
      </template>
    </div>
    <template #footer>
      <div class="recommend-drawer__foot">
        <span>已选 {{ chosenCount }} 项</span>
        <span>
          <el-button :loading="care.saving.value" @click="generateRecommendation">重新生成</el-button>
          <el-button
            type="primary"
            :loading="care.saving.value"
            :disabled="chosenCount === 0 || recommendationExpired"
            @click="confirmRecommendation"
          >
            确认生成护理任务
          </el-button>
        </span>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped>
.recommend-drawer__summary { margin: 0 0 10px; color: #64748b; font-size: 13px; }
.recommend-drawer__alert { margin-bottom: 12px; }
.recommend-drawer__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.candidate-card {
  margin-bottom: 10px;
  padding: 12px 14px;
  border: 1px solid #dbe4ea;
  border-radius: 10px;
  background: #fff;
}
.candidate-card.is-ignored, .candidate-card.is-unchecked { opacity: 0.55; }
.candidate-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.candidate-card__tags { display: inline-flex; align-items: center; gap: 8px; }
.candidate-card__price { color: #b45309; font-weight: 600; font-size: 13px; }
.candidate-card__reasons {
  margin: 8px 0 0;
  padding-left: 18px;
  color: #64748b;
  font-size: 12px;
}
.candidate-card__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 10px;
  font-size: 13px;
}
.candidate-card__foot label { display: inline-flex; align-items: center; gap: 8px; }
</style>
