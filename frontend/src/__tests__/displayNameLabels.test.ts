import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { displayName, nameWithId } from '../utils/labels'

function src(rel: string): string {
  return readFileSync(resolve(__dirname, '..', rel), 'utf8')
}

describe('编号展示：姓名为主、编号副行', () => {
  it('displayName/nameWithId 不把编号当姓名', () => {
    expect(displayName('王建军')).toBe('王建军')
    expect(displayName(null)).toBe('姓名未记录')
    expect(displayName('  ')).toBe('姓名未记录')
    expect(nameWithId('王建军', '3001')).toBe('王建军（编号 3001）')
    expect(nameWithId(null, '3001')).toBe('姓名未记录（编号 3001）')
    expect(nameWithId(null, '1001', '名称未记录')).toBe('名称未记录（编号 1001）')
    expect(nameWithId('心内科', null, '名称未记录')).toBe('心内科')
  })

  it('工作台/床位看板责任医生、住院医师、责任护士显示姓名', () => {
    const workbench = src('views/WorkbenchHomeView.vue')
    expect(workbench).toContain('nameWithId(row.attendingDoctorName, row.attendingDoctorId)')
    expect(workbench).toContain('nameWithId(row.residentDoctorName, row.residentDoctorId)')
    expect(workbench).not.toContain("责任医生 {{ row.attendingDoctorId || '未分配' }}")
    const bed = src('views/BedBoardView.vue')
    expect(bed).toContain('nameWithId(selectedBedEncounter.attendingDoctorName')
    expect(bed).toContain('nameWithId(selectedBedEncounter.residentDoctorName')
    expect(bed).toContain('nameWithId(selectedBedEncounter.primaryNurseName')
    expect(bed).toContain('displayName(enc.patientName)')
    expect(bed).not.toContain('患者 ${enc.patientId}')
    expect(bed).not.toContain('患者 ${item.patientId}')
  })

  it('入院申请医生/患者列/接收弹窗名称、医嘱开立与校对姓名', () => {
    const admission = src('views/AdmissionListView.vue')
    expect(admission).toContain('nameWithId(row.applicantDoctorName, row.applicantDoctorId)')
    expect(admission).toContain('displayName(row.patientName)')
    expect(admission).not.toContain('prop="patientId" label="患者"')
    expect(admission).toContain('activeApplication.expectedCareLevelName')
    expect(admission).toContain('activeApplication.preferredRoomTypeName')
    expect(admission).toContain('activeApplication.targetDepartmentName')
    expect(admission).toContain('bed.wardName')
    expect(admission).not.toContain('病区 {{ bed.wardId }}')
    const orders = src('views/OrderManagementView.vue')
    expect(orders).toContain('nameWithId(row.doctorName, row.doctorId)')
    expect(orders).toContain('nameWithId(row.verifiedByName, row.verifiedBy)')
    expect(orders).not.toContain('开立医生编号 {{ row.doctorId')
  })

  it('门诊页头与队列卡姓名为主、配置维护科室显示名称', () => {
    const station = src('views/OutpatientStationView.vue')
    expect(station).toContain('displayName(selectedPatientName)')
    expect(station).not.toContain('<h1>患者编号')
    const queue = src('components/outpatient/OutpatientQueueSidebar.vue')
    expect(queue).toContain('displayName(currentCall.patientName)')
    expect(queue).toContain('displayName(row.patientName)')
    expect(queue).not.toContain('<strong>挂号 {{ row.registrationId }}</strong>')
    const config = src('views/ConfigManagementView.vue')
    expect(config).toContain('nameWithId(row.departmentName, row.departmentId')
    expect(config).not.toContain('prop="departmentId" label="科室编号"')
  })
})
