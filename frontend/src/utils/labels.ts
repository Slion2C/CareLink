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
  // 病历状态
  PENDING_SIGN: '待签名', RETURNED_QC: '质控退回', VOID: '已作废',
  // 床位/医生分配
  TRANSFER: '转床', ADD_BED: '加床',
  // 角色
  DOCTOR: '医生', EXAM_DOCTOR: '检查医生', PHARMACIST: '药师',
  RESIDENT: '住院医师', ATTENDING: '主治医师', CHIEF: '主任医师',
  NURSE: '护士', HEAD_NURSE: '护士长', QC_OFFICER: '质控员',
  ADMIN: '管理员', PATIENT: '患者',
  // 叫号
  WAITING: '待叫号', CALLED: '已叫号', CALLING: '叫号中', NO_SHOW: '未到诊',
  IN_CONSULTATION: '就诊中', FINISHED: '已完成',
  // 支付/药房
  PAID: '已缴费', UNPAID: '未缴费', PENDING_PAYMENT: '待缴费',
  REFUNDED: '已退款', REFUND_PENDING: '退款中', UNBILLED: '未出账',
  DISPENSED: '已发药', PREPARING: '备药中', READY: '待取药',
  // AI 生成/建议
  GENERATING: '生成中', SUCCEEDED: '已生成', FAILED: '生成失败',
  CANCELLED: '已取消', RUNNING: '处理中', QUEUED: '排队中',
  // 过敏类型/严重度/状态
  DRUG_ALLERGY: '药物过敏', FOOD: '食物过敏', OTHER: '其他过敏',
  MILD: '轻度', MODERATE: '中度', SEVERE: '重度',
  UNKNOWN: '未知待核实', NONE_KNOWN: '未记录已知过敏', HAS_ALLERGY: '有过敏史',
  CONFIRMED: '已确认', UNCONFIRMED: '待确认',
  // 版本/来源/证据支持
  CURRENT: '当前版本', SUPERSEDED: '已被替代', MANUAL: '手工录入',
  AI_GENERATED: 'AI 生成', IMPORTED: '导入',
  SUPPORTED: '有依据支持', UNSUPPORTED: '无依据支持', CONFLICT: '依据冲突',
  NOT_FOUND: '未命中', MATCHED: '已命中',
  // 性别/隔离/床型等配置枚举兜底
  MALE: '男', FEMALE: '女', NONE: '无', CONTACT: '接触隔离',
  DROPLET: '飞沫隔离', AIRBORNE: '空气隔离',
  CHECKED_IN: '已签到', REVIEWED: '已审方', WAIT_PAY: '待缴费', REJECTED: '已驳回',
  LEGACY: '历史旧方', MAINTENANCE: '维护中', CLEANING: '清洁中', OCCUPIED: '已占用', FREE: '空闲',
}
export function labelOf(value?: string | null): string {
  if (!value) return '—'
  const label = LABELS[value]
  if (label) return label
  // 未映射的英文状态码不直接上 UI，统一兜底中文；非状态码文本（如中文名）原样返回
  return /^[A-Z][A-Z0-9_]*$/.test(value) ? '未知状态' : value
}
export function fmtDateTime(value?: string | null): string {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value.replace('T', ' ').slice(0, 16)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}
