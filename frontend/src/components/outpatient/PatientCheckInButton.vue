<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElButton, ElMessage } from 'element-plus'
import {
  patientSelfCheckIn,
  type OutpatientCheckInView,
} from '../../api/outpatientCall'

/**
 * 患者自助签到按钮：挂在患者端「我的挂号」列表行上，
 * 仅 RESERVED（已预约未签到）状态显示；签到成功后通知父级刷新状态。
 * 沈组前端暂无患者端挂号页，本组件供统一前端/患者端挂载。
 */
const props = defineProps<{
  registrationId: string
  patientId: string
  status: string
}>()

const emit = defineEmits<{
  checkedIn: [view: OutpatientCheckInView]
}>()

const loading = ref(false)
const visible = computed(() => props.status === 'RESERVED')

async function onCheckIn() {
  if (loading.value) return
  loading.value = true
  try {
    const view = await patientSelfCheckIn(
      props.registrationId,
      props.patientId,
      `patient-check-in-${props.registrationId}`,
    )
    ElMessage.success('签到成功，请留意叫号')
    emit('checkedIn', view)
  } catch {
    ElMessage.error('签到失败，请稍后重试或到服务台办理')
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <ElButton
    v-if="visible"
    type="primary"
    size="small"
    :loading="loading"
    @click="onCheckIn"
  >
    签到
  </ElButton>
</template>
