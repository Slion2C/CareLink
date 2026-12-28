const LABELS: Record<string, string> = {
  ACTIVE: '启用', INACTIVE: '停用', DISABLED: '停用',
  DRAFT: '草稿', SIGNED: '已签名', ARCHIVED: '已归档', RETURNED: '已退回',
  RESIDENT_DRAFT: '住院医师草稿',
  ASSIGNED: '待执行', IN_PROGRESS: '执行中', COMPLETED: '已完成', SKIPPED: '已跳过',
  // 执行计划 / 护理任务状态（Phase 5）
  TASK_CREATED: '已生成任务', EXECUTED: '已执行', DELAYED: '已延迟',
  PARTIAL: '部分完成', PATIENT_REFUSED: '患者拒绝',
  STOPPED: '已停止', SUBMITTED: '已提交', SETTLED: '已结算', EXPIRED: '已过期',
  RESERVED: '已预约', VISITED: '已就诊', DONE: '已完成', AVAILABLE: '空闲',
  PENDING_VERIFY: '待护士校对', RETURNED_ORDER: '已驳回',
  PENDING: '待处理', UNACKED: '未签收', ACKED: '已签收', CLOSED: '已关闭',
  IN_HOSPITAL: '在院', PRE_ADMISSION: '预住院', DISCHARGED: '已出院',
  DAILY_COURSE: '日常病程记录', FIRST_COURSE: '首次病程记录', ADMISSION: '入院记录', WARD_ROUND: '查房记录',
  DISCHARGE: '出院小结', SUMMARY: '阶段小结', RESCUE: '抢救记录', OPERATION: '手术记录',
  OUTPATIENT_INITIAL: '门诊初诊病历', OUTPATIENT_FOLLOWUP: '门诊复诊病历',
  OUTPATIENT: '门诊病历', INPATIENT: '住院病历', PROFILE: '患者档案',
  DRUG: '药品费', ORDER_ITEM: '医嘱项目费', BED: '床位费', NURSING: '护理费', EXAM: '检查费', LAB: '检验费',
  LIS: '检验', PACS: '影像检查',
  IMPROVED: '好转出院', WITH_MEDS: '带药出院', PENDING_LAB: '未回结果随访', DEATH: '死亡',
  CURED: '治愈出院', TRANSFERRED: '转院', DECEASED: '死亡', AGAINST_ADVICE: '自动出院',
  SUMMARY_PENDING: '待出院小结', SETTLEMENT_PENDING: '待结算', PENDING_DISCHARGE: '待出院', WAIT_BED: '待床位',
  DAY: '白班', NIGHT: '大夜班', EVENING: '小夜班',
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
  MANUAL_EDIT: '手工编辑', AMENDMENT: '医生修订', AI_ASSISTED: 'AI 辅助', COPIED: '复制创建',
  AI_GENERATED: 'AI 生成', IMPORTED: '导入',
  SUPPORTED: '有依据支持', UNSUPPORTED: '无依据支持', CONFLICT: '依据冲突',
  NOT_FOUND: '未命中', MATCHED: '已命中', UNAVAILABLE: '暂不可用',
  // 性别/隔离/床型等配置枚举兜底
  MALE: '男', FEMALE: '女', NONE: '无', CONTACT: '接触隔离',
  DROPLET: '飞沫隔离', AIRBORNE: '空气隔离',
  CHECKED_IN: '已签到', REVIEWED: '已审方', WAIT_PAY: '待缴费', REJECTED: '已驳回',
  LEGACY: '历史旧方', MAINTENANCE: '维护中', CLEANING: '清洁中', OCCUPIED: '已占用', FREE: '空闲',
  // 房型
  SINGLE: '单人间', DOUBLE: '双人间', TRIPLE: '三人间', QUAD: '四人间', SUITE: '套房', STANDARD: '标准间',
  // 医保类型 / 费用拆分状态（issue #22）
  EMPLOYEE_MI: '职工医保', RESIDENT_MI: '居民医保', SELF_PAY: '自费',
  COMMERCIAL: '商业保险', CROSS_PROVINCE: '异地医保',
  SPLIT: '已拆分', PENDING_INSURANCE: '待确认',
  // 费用分类（与 DRUG/BED/NURSING/EXAM/LAB 等既有映射共用）
  TREATMENT: '治疗费', CONSULT: '会诊费', CONSULTATION: '诊查费', SURGERY: '手术费',
  ANESTHESIA: '麻醉费', MATERIAL: '材料费', BLOOD: '输血费', OXYGEN: '吸氧费',
  REHAB: '康复费', REHABILITATION: '康复费', TCM: '中药费',
  BED_DAILY: '床位费', NURSING_DAILY: '护理费',
  // 护理分期 / 服务推荐分类（issue #23；NURSING/TREATMENT 在通用表是费用语境，
  // 服务分类必须走下方 SERVICE_CATEGORY_LABELS，不可直接用 labelOf）
  EARLY: '初期', PROGRESSIVE: '进展期', LATE: '晚期',
  MONITORING: '监测', EDUCATION: '宣教',
  // 医嘱频次 / 执行周期（Phase 5；与后端频次码一致，英文码不裸露上 UI）
  QD: '每日一次（QD）', BID: '每日两次（BID）', TID: '每日三次（TID）',
  QID: '每日四次（QID）', QOD: '隔日一次（QOD）',
  Q4H: '每4小时一次（Q4H）', Q6H: '每6小时一次（Q6H）',
  Q8H: '每8小时一次（Q8H）', Q12H: '每12小时一次（Q12H）',
  QN: '每晚一次（QN）', ONCE: '仅一次', DAILY: '每日一次（QD）',
  // 病情严重度 / 检查检验 / 过号恢复（问题组B 泄漏全扫）
  STABLE: '平稳', SERIOUS: '较重', CRITICAL: '危重',
  CHECK: '检查', INSPECTION: '检验',
  NOT_CHECKED_IN: '未签到', WAIT_CHECK_IN: '待签到',
  EXECUTING: '执行中', OPENED: '已开立', PENDING_PAY: '待缴费',
  REQUESTED: '撤销处理中', CANCELLING: '撤销中', REFUNDING: '退款中',
  NOT_PAID: '未缴费', ADMITTED: '已入院', LOCAL: '本地结算',
  EXCLUDED: '已排除', REFUTED: '已排除', REVOKED: '已撤回',
  ALL_EQUIPMENT_MAINTENANCE: '仪器全部维修', NO_EQUIPMENT: '无可用仪器',
  ALLERGY_UNKNOWN: '过敏史未知', ALLERGY_UNAVAILABLE: '过敏史未获取',
  HIGH_RISK: '高危', OVERDUE: '已逾期',
  RECORD_SIGNED: '病历已签名', RECORD_GENERATED: '病历已生成',
  // 高级配置（RAG 文档/技能/分区）与配置管理下拉
  GUIDELINE: '临床指南', DRUG_KB: '药品知识库', QC_RULE: '质控规则',
  DEPRECATED: '已废弃', MIXED: '不限性别', TEMPORARY: '临时床',
  ICU: '重症监护床（ICU）', ORDER: '医嘱', DISCHARGE_CRITERIA: '出院标准',
  // Batch 3 补全：高频无歧义状态/动作/来源/类别码
  SAVED: '已保存', ATTENDING_REVIEW: '上级医师审签', ADD: '新增', REMOVE: '删除', UPDATE: '修改',
  DIRECTLY_SUPPORTED: '直接证据支持', DOCTOR_INPUT: '医生录入', AI_INFERENCE: 'AI 推理',
  EXAM_REPORT: '检查检验报告', PRESCRIPTION: '门诊处方', OUTPATIENT_EXAM: '门诊检查', OUTPATIENT_PRESCRIPTION: '门诊处方',
  CRITICAL_VALUE: '危急值处置', HIGH: '高危', CONTRAINDICATED: '禁忌', LOW: '低危', WARNING: '警告',
  NORMAL: '正常', POSITIVE: '阳性', NEGATIVE: '阴性',
  LOCAL_WITH_PAYMENT: '本地结算（含缴费单）', RELEASED: '已释放', ENDED: '已结束',
  CONSULTANT: '会诊医师', PROPOSED: '已生成建议', GENERATED: '已生成', EMERGENCY_NOTE: '急诊病历',
  SUBMITTING: '提交中', PENDING_UPLOAD: '待上传',
  MEDICATION: '给药', INJECTION: '注射', LAB_COLLECT: '检验采集', EXAM_TRANSPORT: '检查护送', NURSING_CARE: '护理操作',
}
/** 过敏审计动作中文名；未知英文码兜底中文，英文码不上 UI。 */
export const ALLERGY_ACTION_LABELS: Record<string, string> = {
  CREATE: '新增过敏记录',
  UPDATE: '更正过敏明细',
  REVIEW_CONFIRMED: '复核确认过敏',
  REVIEW_EXCLUDED: '复核排除过敏',
  REVIEW_PENDING: '撤回复核（待确认）',
  REVIEW_NONE_KNOWN: '复核为无已知过敏',
  DEMO_SEED: '系统初始化',
  SEED_INIT: '系统初始化',
}
export function allergyActionLabel(value?: string | null): string {
  if (!value) return '—'
  return ALLERGY_ACTION_LABELS[value] ?? '过敏档案变更'
}

/** 病历章节码中文名（冲突/差异/证据页签共用）；未知英文码兜底中文。 */
export const EMR_SECTION_LABELS: Record<string, string> = {
  HPI: '现病史',
  chiefComplaint: '主诉',
  presentIllness: '现病史',
  pastHistory: '既往史',
  personalHistory: '个人史',
  familyHistory: '家族史',
  allergyHistory: '过敏史',
  physicalExam: '体格检查',
  auxiliaryExam: '辅助检查',
  diagnosticBasis: '诊断依据',
  qcSupplement: '质控补充说明',
  diagnosis: '初步诊断',
  initialDiagnosis: '初步诊断',
  admissionDiagnosis: '入院诊断',
  dischargeDiagnosis: '出院诊断',
  treatmentPlan: '处理计划',
  criticalValueDisposition: '危急值处置',
  note: '病程记录',
}
export function emrSectionLabel(value?: string | null): string {
  if (!value) return '病历章节'
  if (EMR_SECTION_LABELS[value]) return EMR_SECTION_LABELS[value]
  // 已是中文标题原样返回；未知英文码不裸露
  return /[\u4e00-\u9fff]/.test(value) ? value : '病历章节'
}

/** 病历章节展示标题：合法中文标题原样保留，英文 code/缺失标题统一映射中文。 */
export function emrSectionTitle(section?: { code?: string | null; title?: string | null } | null): string {
  const rawTitle = section?.title?.trim() || ''
  if (/[\u4e00-\u9fff]/.test(rawTitle)) return rawTitle
  return emrSectionLabel(rawTitle || section?.code)
}

export function labelOf(value?: string | null): string {
  if (!value) return '—'
  const label = LABELS[value]
  if (label) return label
  // 未映射的英文状态码不直接上 UI，统一兜底中文；非状态码文本（如中文名）原样返回
  return /^[A-Z][A-Z0-9_]*$/.test(value) ? '未知状态' : value
}

/** 检查单 AI 建议状态专用文案（READY 在通用表是药房待取药，不可复用 labelOf）。 */
export function examAdviceStatusLabel(value?: string | null): string {
  if (value === 'READY') return '已就绪'
  if (value === 'FAILED') return '获取失败'
  if (value === 'NONE') return '暂无'
  return '暂无'
}

/** 床位分配类型专用文案（ADMISSION 在通用表是入院记录，不可复用 labelOf）。 */
export function bedAssignmentTypeLabel(value?: string | null): string {
  if (value === 'ADMISSION') return '入院分床'
  if (value === 'TRANSFER') return '转床'
  if (value === 'ADD_BED') return '临时加床'
  return '床位分配'
}

const INTERNAL_ID_FIELD = '(?:encounterId|patientId|registrationId|doctorId|nurseId|wardId|bedId|roomId|departmentId|examOrderId|examRequestId|prescriptionId|recordId|alertId|taskId|orderId|chargeId|dischargeId|fileId|archiveId|sessionId|userId|medicalTechnologyId|equipmentId|resultFileId|consultationId|versionId|applicationId|planId|itemId)'
const KEEP_CAPS = new Set(['SBAR', 'LIS', 'PACS', 'AI', 'PDA', 'ICD', 'RAG', 'CAD', 'JSON', 'QD', 'BID', 'TID', 'QID', 'QOD', 'QN'])

/**
 * 自由文本净化（助手回复 / SBAR 交接文本 / 工具摘要等渲染层）：
 * 剔除内部 ID 字段赋值（encounterId=… 等），已知英文状态码转中文，
 * 未知下划线英文码兜底「未知状态」，不让内部编号与英文码裸露上 UI。
 * 仅作用于展示文本，不改后端数据与记忆逻辑。
 */
export function sanitizeDisplayText(value?: string | null): string {
  if (!value) return ''
  let text = String(value)
  // encounterId=123 / encounterId: 123 / 「encounterId」123 等赋值形态整段剔除
  text = text.replace(new RegExp(`[（(【\\[]?\\s*${INTERNAL_ID_FIELD}\\s*[:=：]\\s*[A-Za-z0-9_-]+\\s*[)）】\\]]?`, 'g'), '')
  text = text.replace(new RegExp(`\\b${INTERNAL_ID_FIELD}\\b`, 'g'), '')
  // 已知英文码（长码优先，避免 CHECKED_IN 被 CHECK 先截断）
  const codes = Object.keys(LABELS).sort((a, b) => b.length - a.length)
  for (const code of codes) {
    if (KEEP_CAPS.has(code)) continue
    text = text.replace(new RegExp(`\\b${code}\\b`, 'g'), LABELS[code])
  }
  // 未知下划线英文码（如 FOO_BAR）兜底中文；纯大写单词仅在明确状态语境外保留（如药名缩写）
  text = text.replace(/\b[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+\b/g, (match) =>
    KEEP_CAPS.has(match) ? match : '未知状态')
  // 清理剔除后残留的空括号与多余分隔符
  text = text
    .replace(/[（(]\s*[)）]/g, '')
    .replace(/([，。；、：:])\s*([，。；、])/g, '$2')
    .replace(/[ \t]{2,}/g, ' ')
    .replace(/^\s*[，。；、：:]\s*/gm, '')
  return text.trim()
}

/**
 * 医嘱频次中文名（Phase 5）：与后端频次码一致，
 * 含 Q4H/Q6H/Q8H/Q12H/QN；未知编码兜底中文，英文码不上 UI。
 * 医嘱页 FREQUENCY_OPTIONS 的 value 集合须与本表键集合一致（有测试锁定）。
 */
export const FREQUENCY_LABELS: Record<string, string> = {
  QD: '每日一次（QD）',
  BID: '每日两次（BID）',
  TID: '每日三次（TID）',
  QOD: '隔日一次（QOD）',
  Q4H: '每4小时一次（Q4H）',
  Q6H: '每6小时一次（Q6H）',
  Q8H: '每8小时一次（Q8H）',
  Q12H: '每12小时一次（Q12H）',
  QN: '每晚一次（QN）',
}
export function frequencyLabel(value?: string | null): string {
  const code = value?.trim().toUpperCase()
  if (!code) return '—'
  if (FREQUENCY_LABELS[code]) return FREQUENCY_LABELS[code]
  // 执行周期码 ONCE/DAILY 等走通用表；其余未知英文码兜底中文
  const mapped = labelOf(code)
  return mapped === '未知状态' ? '未知频次' : mapped
}
/** 医保类型中文名；未知/缺失返回「未知」，不默认成自费。 */
export const INSURANCE_TYPE_LABELS: Record<string, string> = {
  EMPLOYEE_MI: '职工医保',
  RESIDENT_MI: '居民医保',
  SELF_PAY: '自费',
  COMMERCIAL: '商业保险',
  CROSS_PROVINCE: '异地医保',
}
export function insuranceTypeLabel(value?: string | null): string {
  if (!value) return '未知'
  return INSURANCE_TYPE_LABELS[value] ?? '未知'
}

/**
 * 费用分类中文名：后端 categoryLabel 优先；缺失时按分类编码映射。
 * OTHER 在通用 LABELS 中是「其他过敏」，费用语境必须覆盖为「其他费用」。
 */
export const CHARGE_CATEGORY_LABELS: Record<string, string> = {
  BED: '床位费', BED_DAILY: '床位费',
  NURSING: '护理费', NURSING_DAILY: '护理费',
  DRUG: '药品费', EXAM: '检查费', LAB: '检验费',
  ORDER_ITEM: '医嘱项目费', TREATMENT: '治疗费',
  CONSULT: '会诊费', CONSULTATION: '诊查费',
  SURGERY: '手术费', ANESTHESIA: '麻醉费',
  MATERIAL: '材料费', BLOOD: '输血费', OXYGEN: '吸氧费',
  REHAB: '康复费', REHABILITATION: '康复费', TCM: '中药费',
  OTHER: '其他费用',
}
export function chargeCategoryLabel(
  category?: string | null,
  categoryLabel?: string | null,
  fallbackSourceType?: string | null,
): string {
  const provided = categoryLabel?.trim()
  // 后端给的中文标签优先；若误传英文编码则走本地映射，英文码不上 UI
  if (provided && !/^[A-Z][A-Z0-9_]*$/.test(provided)) return provided
  const code = category?.trim() || provided || ''
  if (code && CHARGE_CATEGORY_LABELS[code]) return CHARGE_CATEGORY_LABELS[code]
  if (code) {
    const mapped = labelOf(code)
    if (mapped !== '未知状态' && mapped !== '—') return mapped
  }
  const source = fallbackSourceType?.trim()
  if (source && CHARGE_CATEGORY_LABELS[source]) return CHARGE_CATEGORY_LABELS[source]
  if (source) {
    const mapped = labelOf(source)
    if (mapped !== '未知状态' && mapped !== '—') return mapped
  }
  return '其他费用'
}

/**
 * 过敏类型中文名：DRUG 在通用 LABELS 中是费用语境「药品费」，
 * 过敏语境必须覆盖为「药物过敏」，不可直接用 labelOf。
 */
export const ALLERGY_TYPE_LABELS: Record<string, string> = {
  DRUG: '药物过敏', FOOD: '食物过敏', OTHER: '其他过敏',
}
export function allergyTypeLabel(value?: string | null): string {
  if (!value) return '—'
  return ALLERGY_TYPE_LABELS[value] ?? '其他过敏'
}
/** 过敏严重度中文名（MODERATE→中度等）；未知编码兜底中文，英文码不上 UI。 */
export function allergySeverityLabel(value?: string | null): string {
  if (!value) return '—'
  const mapped = labelOf(value)
  return mapped === '未知状态' ? '未知' : mapped
}

/** 病情分期中文名（issue #23）；未知编码兜底中文，英文码不上 UI。 */
export const CARE_STAGE_LABELS: Record<string, string> = {
  EARLY: '初期',
  PROGRESSIVE: '进展期',
  LATE: '晚期',
}
export function careStageLabel(value?: string | null): string {
  if (!value) return '未评估'
  return CARE_STAGE_LABELS[value] ?? '未知分期'
}

/**
 * 推荐服务分类中文名（issue #23）。
 * NURSING/TREATMENT 在通用 LABELS 中是「护理费/治疗费」费用语境，
 * 服务分类语境必须用本表覆盖为「护理/治疗」。
 */
export const SERVICE_CATEGORY_LABELS: Record<string, string> = {
  NURSING: '护理',
  TREATMENT: '治疗',
  MONITORING: '监测',
  EDUCATION: '宣教',
}
export function serviceCategoryLabel(value?: string | null): string {
  if (!value) return '其他服务'
  return SERVICE_CATEGORY_LABELS[value] ?? '其他服务'
}

/** 服务推荐排序来源中文名：智能排序（AI 异序）/ 规则排序（含 AI 同序）/ 无候选。 */
export const RECOMMENDATION_ENGINE_LABELS: Record<string, string> = {
  HYBRID: '智能排序',
  RULE: '规则排序',
  NONE: '无候选',
}
export function recommendationEngineLabel(value?: string | null): string {
  if (!value) return '规则排序'
  return RECOMMENDATION_ENGINE_LABELS[value] ?? '规则排序'
}

/**
 * 床位状态统一文案（全站唯一口径，与后端 AssistantClinicalFormatter.bedStatusLabel 一致）：
 * 空闲 / 已预约 / 已占用 / 清洁中 / 维护中 / 停用（与通用 labelOf 同口径，
 * 旧叫法空床/已预留/占用中/消毒中/维修中不再用作状态名）。
 */
export const BED_STATUS_LABELS: Record<string, string> = {
  AVAILABLE: '空闲', FREE: '空闲', RESERVED: '已预约', OCCUPIED: '已占用',
  CLEANING: '清洁中', MAINTENANCE: '维护中', DISABLED: '停用', LOCKED: '已锁定',
}
export function bedStatusLabel(value?: string | null): string {
  if (!value) return '—'
  return BED_STATUS_LABELS[value] ?? '未知状态'
}

/** 班次统一文案（全站唯一口径）：白班 / 小夜班 / 大夜班。 */
export const SHIFT_LABELS: Record<string, string> = {
  DAY: '白班', EVENING: '小夜班', NIGHT: '大夜班',
}
export function shiftLabel(value?: string | null): string {
  if (!value) return '—'
  return SHIFT_LABELS[value] ?? '未知班次'
}

/** 临床路径项目分类中文名（EXAM/NURSING 通用表是费用语境，必须覆盖）。 */
export const PATHWAY_ITEM_CATEGORY_LABELS: Record<string, string> = {
  ORDER: '医嘱', LAB: '检验', EXAM: '检查', NURSING: '护理',
  MONITORING: '监测', EDUCATION: '宣教', DISCHARGE_CRITERIA: '出院标准',
}
export function pathwayItemCategoryLabel(value?: string | null): string {
  if (!value) return '—'
  return PATHWAY_ITEM_CATEGORY_LABELS[value] ?? '其他分类'
}

const SHANGHAI_FORMAT = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hour12: false,
})

/** 时间统一按 Asia/Shanghai 显示（后端 UTC 存储），不依赖浏览器本地时区。 */
export function fmtDateTime(value?: string | null): string {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value.replace('T', ' ').slice(0, 16)
  const parts = Object.fromEntries(
    SHANGHAI_FORMAT.formatToParts(d).map((part) => [part.type, part.value]),
  )
  const hour = parts.hour === '24' ? '00' : parts.hour
  return `${parts.year}-${parts.month}-${parts.day} ${hour}:${parts.minute}`
}

const SHANGHAI_DATE_FORMAT = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric', month: '2-digit', day: '2-digit',
})

/** 按 Asia/Shanghai 取日期（YYYY-MM-DD），不做 UTC 切片（凌晨 0–8 点不再差一天）。 */
export function fmtDateShanghai(value?: string | Date | null): string {
  if (!value) return '—'
  const d = value instanceof Date ? value : new Date(value)
  if (Number.isNaN(d.getTime())) {
    return typeof value === 'string' ? value.slice(0, 10) : '—'
  }
  const parts = Object.fromEntries(
    SHANGHAI_DATE_FORMAT.formatToParts(d).map((part) => [part.type, part.value]),
  )
  return `${parts.year}-${parts.month}-${parts.day}`
}

/** Asia/Shanghai 的今天（新建病历默认日期等），不依赖浏览器时区与 UTC 日期。 */
export function todayInShanghai(now: Date = new Date()): string {
  return fmtDateShanghai(now)
}

/** 日期字符串加减天数（按日历日运算，不经本地时区/UTC 转换，避免差一天）。 */
export function addDaysToDateString(date: string, days: number): string {
  const [year, month, day] = date.split('-').map(Number)
  const d = new Date(Date.UTC(year, month - 1, day + days))
  const y = d.getUTCFullYear()
  const m = String(d.getUTCMonth() + 1).padStart(2, '0')
  const dd = String(d.getUTCDate()).padStart(2, '0')
  return `${y}-${m}-${dd}`
}

/** 展示姓名：后端补的 name 为主；查不到姓名时显示兜底文案，绝不把编号当姓名。 */
export function displayName(name?: string | null, fallback = '姓名未记录'): string {
  const trimmed = name?.trim()
  return trimmed ? trimmed : fallback
}

/** 姓名为主、编号作副信息：如「王建军（编号 3001）」；无姓名时「姓名未记录（编号 3001）」。 */
export function nameWithId(
  name?: string | null,
  id?: string | null,
  fallback = '姓名未记录',
): string {
  const main = displayName(name, fallback)
  const code = id?.trim()
  return code ? `${main}（编号 ${code}）` : main
}
