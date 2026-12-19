import { defineStore } from 'pinia'
import { ref } from 'vue'

export const useInpatientContextStore = defineStore('inpatientContext', () => {
  const admissionNo = ref('IP20261219001')
  const patientName = ref('王建国')
  const wardName = ref('呼吸三病区')
  const bedCode = ref('03-12')
  const diagnosis = ref('社区获得性肺炎（非重症）')
  const allergies = ref<string[]>(['青霉素类（皮疹）'])

  function setPatient(ctx: {
    admissionNo: string
    patientName: string
    wardName: string
    bedCode: string | null
    diagnosis: string
    allergies?: string[]
  }) {
    admissionNo.value = ctx.admissionNo
    patientName.value = ctx.patientName
    wardName.value = ctx.wardName
    bedCode.value = ctx.bedCode || '待分配'
    diagnosis.value = ctx.diagnosis
    allergies.value = ctx.allergies || []
  }

  return { admissionNo, patientName, wardName, bedCode, diagnosis, allergies, setPatient }
})
