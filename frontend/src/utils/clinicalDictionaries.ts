/**
 * 临床基础字典（科室/专科/医生/药品）：无列表接口的场景用字典下拉替代手输编号，
 * 显示名称、提交编号。科室与医生目录与后端医护目录（StubStaffPort）保持一致；
 * 联调环境科室编号不同时，下拉保留 filterable + allow-create 可录入真实编号。
 */

export interface DictionaryOption {
  value: string
  label: string
}

export const DEPARTMENT_OPTIONS: DictionaryOption[] = [
  { value: '1001', label: '心内科' },
  { value: '1002', label: '呼吸内科' },
  { value: '1003', label: '检验科' },
  { value: '1004', label: '药房' },
]

export function departmentLabel(departmentId: string | null | undefined): string {
  if (!departmentId) return '—'
  return DEPARTMENT_OPTIONS.find((item) => item.value === departmentId)?.label ?? departmentId
}

/** 专科匹配词：后端按医生 specialty/specialtyTags 包含匹配，值即专科名称。 */
export const SPECIALTY_OPTIONS: DictionaryOption[] = [
  { value: '心血管', label: '心血管' },
  { value: '冠脉', label: '冠脉介入' },
  { value: '呼吸', label: '呼吸' },
  { value: '危重', label: '危重症' },
  { value: '检验', label: '检验' },
  { value: '药学', label: '药学' },
]

export interface DoctorOption extends DictionaryOption {
  title: string
  departmentId: string
}

/** 医生目录（与后端医护目录一致）；有推荐候选接口的场景优先用候选，此为兜底字典。 */
export const DOCTOR_OPTIONS: DoctorOption[] = [
  { value: '3001', label: '王建军 · 住院医师', title: 'RESIDENT', departmentId: '1001' },
  { value: '3002', label: '李晓梅 · 住院医师', title: 'RESIDENT', departmentId: '1002' },
  { value: '3003', label: '张志强 · 主治医师', title: 'ATTENDING', departmentId: '1001' },
  { value: '3004', label: '刘国栋 · 主任医师', title: 'CHIEF', departmentId: '1001' },
  { value: '3005', label: '陈慧 · 检查医生', title: 'EXAM_DOCTOR', departmentId: '1003' },
  { value: '3006', label: '赵敏 · 药师', title: 'PHARMACIST', departmentId: '1004' },
]

export function doctorLabel(doctorId: string | null | undefined): string {
  if (!doctorId) return '—'
  return DOCTOR_OPTIONS.find((item) => item.value === doctorId)?.label ?? `医生 ${doctorId}`
}

/** 门诊药品字典（与药房药品目录一致）；无药品目录列表接口，处方明细按名称选择。 */
export const DRUG_OPTIONS: Array<DictionaryOption & { usage: string }> = [
  { value: '5', label: '阿莫西林胶囊 0.25g', usage: '每次1粒，每日3次' },
  { value: '6', label: '布洛芬缓释胶囊 0.3g', usage: '每次1粒，每日2次' },
  { value: '7', label: '华法林钠片 2.5mg', usage: '每次1片，每日1次' },
  { value: '8', label: '阿司匹林肠溶片 100mg', usage: '每次1片，每日1次' },
  { value: '9', label: '奥司他韦胶囊 75mg', usage: '每次1粒，每日2次' },
]

/** 护士目录（与后端护士目录一致）；有工作量/候选接口的场景优先用接口名单。 */
export const NURSE_OPTIONS: DictionaryOption[] = [
  { value: '4010', label: '吴秀英 · 护士长' },
  { value: '4011', label: '周丽娟 · 护士' },
]
