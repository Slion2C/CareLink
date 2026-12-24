const LABELS: Record<string, string> = {
  ACTIVE: '启用', INACTIVE: '停用', DISABLED: '停用',
  DRAFT: '草稿', SIGNED: '已签名', ARCHIVED: '已归档', RETURNED: '已退回',
  RESIDENT_DRAFT: '住院医师草稿',
  ASSIGNED: '待执行', IN_PROGRESS: '执行中', COMPLETED: '已完成', SKIPPED: '已跳过',
  PENDING: '待处理', UNACKED: '未签收', ACKED: '已签收', CLOSED: '已关闭',
  IN_HOSPITAL: '在院', PRE_ADMISSION: '预住院', DISCHARGED: '已出院',
  DAILY_COURSE: '日常病程记录', FIRST_COURSE: '首次病程记录', ADMISSION: '入院记录',
  OUTPATIENT: '门诊病历', INPATIENT: '住院病历', PROFILE: '患者档案',
  DRUG: '药品费', ORDER_ITEM: '医嘱项目费', BED: '床位费', NURSING: '护理费', EXAM: '检查费', LAB: '检验费',
  IMPROVED: '好转出院', CURED: '治愈出院', TRANSFERRED: '转院', DECEASED: '死亡', AGAINST_ADVICE: '自动出院',
  DAY: '白班', NIGHT: '夜班', EVENING: '晚班',
}
export function labelOf(value?: string | null): string {
  if (!value) return '—'
  return LABELS[value] ?? value
}
export function fmtDateTime(value?: string | null): string {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value.replace('T', ' ').slice(0, 16)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}
