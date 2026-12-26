import { ApiError } from '../api/client'

const DEFAULT_FALLBACK = '操作未能完成，请稍后重试'

const CODE_FALLBACKS: Record<number, string> = {
  50001: '输入信息不完整或格式有误，请检查后重试',
  50002: '登录状态已失效，请重新登录',
  50003: '当前账号暂无此操作权限，或超出所属病区/患者范围',
  50004: '未找到相关记录，可能已被删除或变更，请刷新后重试',
  50005: '当前状态不支持此操作，请刷新页面核对最新状态',
  50006: '所选床位已被占用或预留，请刷新床位看板后重新选择',
  50007: '数据已被其他人更新，请刷新页面获取最新内容后重试',
  50008: '检测到重复提交且内容已变化，请刷新页面后重新操作',
  50009: 'AI 生成结果未通过临床规范校验，请重试或改用手工录入',
  50010: '关联外部服务暂不可用，请稍后重试',
  50011: '操作确认已失效或已过期，请重新发起确认',
  50012: '系统暂时繁忙，请稍后重试',
  0: '网络连接异常，请检查网络或服务状态后重试',
}

const STATUS_CONSTANT_FALLBACKS: Record<string, string> = {
  VERSION_CONFLICT: CODE_FALLBACKS[50007],
  STATE_CONFLICT: CODE_FALLBACKS[50005],
  BAD_REQUEST: CODE_FALLBACKS[50001],
  INVALID_PARAMETER: CODE_FALLBACKS[50001],
  UNAUTHORIZED: CODE_FALLBACKS[50002],
  FORBIDDEN: CODE_FALLBACKS[50003],
  NOT_FOUND: CODE_FALLBACKS[50004],
  IDEMPOTENCY_CONFLICT: CODE_FALLBACKS[50008],
  AI_OUTPUT_INVALID: CODE_FALLBACKS[50009],
  EXTERNAL_DEPENDENCY_UNAVAILABLE: CODE_FALLBACKS[50010],
  CONFIRMATION_REQUIRED: CODE_FALLBACKS[50011],
  INTERNAL_SERVER_ERROR: CODE_FALLBACKS[50012],
  SERVICE_UNAVAILABLE: '服务暂时繁忙，请稍后重试',
  'BAD GATEWAY': '服务暂时繁忙，请稍后重试',
}

const FIELD_REPLACEMENTS: Array<[RegExp, string]> = [
  [/\boverrideReason\b/gi, '放行说明'],
  [/\bconsentDocRef\b/gi, '告知书签字凭证'],
  [/\battestation\b/gi, '签名确认声明'],
  [/\bpreferredBedId\b/gi, '目标床位'],
  [/\breserveBed\s*=\s*true\b/gi, '勾选预留床位'],
  [/\bIdempotency-Key\b/gi, '防重提交标识'],
  [/\battendingDoctorId\b/gi, '主治医生'],
  [/\bresidentDoctorId\b/gi, '住院医师'],
  [/\bmedicalTechnologyId\b/gi, '检查项目'],
  [/\ballergenName\b/gi, '过敏原名称'],
  [/\bpayerUserId\b/gi, '付款人账号'],
  [/\bencounterId\b/gi, '住院记录'],
  [/\bregistrationId\b/gi, '挂号单'],
  [/\bpatientId\b/gi, '患者'],
  [/\ballergyId\b/gi, '过敏记录'],
  [/\brecordType\b/gi, '病历类型'],
  [/\bvisitDate\b/gi, '就诊日期'],
  [/\bfinishTime\b/gi, '完成时间'],
  [/\bassignReason\b/gi, '分派原因'],
  [/\breturnReason\b/gi, '退回原因'],
  [/\breviewRemark\b/gi, '审方备注'],
  [/\bpayOrderNo\b/gi, '缴费单号'],
  [/\brefundNo\b/gi, '退款单号'],
  [/\bpayStatus\b/gi, '缴费状态'],
  [/\bexamState\b/gi, '检查状态'],
  [/\btechType\b/gi, '项目类型'],
  [/\bfromDate\b/gi, '开始日期'],
  [/\btoDate\b/gi, '结束日期'],
  [/\bunitPrice\b/gi, '单价'],
  [/\bquantity\b/gi, '数量'],
  [/\bamount\b/gi, '金额'],
  [/\bragScope\b/gi, '检索范围'],
  [/\btopK\b/gi, '召回条数'],
  [/\bminScore\b/gi, '最低相关度阈值'],
  [/\bversion\b/gi, '数据版本'],
  [/\bdrugId\b/gi, '药品'],
  [/\bwardId\b/gi, '病区'],
  [/\bbedId\b/gi, '床位'],
  [/\breason\b/gi, '原因'],
  [/\btitle\b/gi, '标题'],
  [/\bcontent\b/gi, '内容'],
  [/\bToken\b/gi, '登录凭证'],
  [/\bSchema\b/gi, '格式规范'],
  [/\bISO[-\s]?8601\b/gi, '标准日期时间'],
  [/\bYYYY-MM-DD\b/gi, '年-月-日'],
  [/\bREFUND_PENDING\b/g, '「退款处理中」'],
  [/\bTRANSFER\b/g, '转床'],
  [/\bPENDING_SIGN\b/g, '待签名'],
  [/\bRETURNED_QC\b/g, '质控退回'],
  [/\bNONE_KNOWN\b/g, '无已知过敏'],
  [/\bHAS_ALLERGY\b/g, '有过敏史'],
  [/\bALLERGY_UNKNOWN\b/g, '过敏史未核实'],
  [/\bSUPERSEDED\b/g, '已被新版本替代'],
  [/\bqcRevisionNotice\b/g, '质控修订提示'],
  [/\bEARLY\b/g, '初期'],
  [/\bPROGRESSIVE\b/g, '进展期'],
  [/\bLATE\b/g, '晚期'],
  [/\bREJECTED\b/g, '驳回或退回'],
  [/\bRETURNED\b/g, '驳回或退回'],
  [/\bNEGATIVE\b/g, '阴性'],
  [/\bPOSITIVE\b/g, '阳性'],
]

function hasChinese(value: string): boolean {
  return /[\u4e00-\u9fa5]/.test(value)
}

function httpStatusMessage(status: number): string | null {
  if (status === 401) return '登录状态已失效，请重新登录'
  if (status === 403) return '当前账号暂无此操作权限'
  if (status === 404) return '未找到对应服务或记录，请刷新后重试'
  if (status === 405) return '当前操作暂不支持，请刷新页面后重试'
  if (status === 408 || status === 504) return '请求响应超时，请稍后重试'
  if (status === 409) return '数据状态已发生变化，请刷新页面后重试'
  if (status === 422) return '提交内容未通过校验，请核对后重试'
  if (status === 424) return '关联外部服务暂不可用，请稍后重试'
  if (status === 429) return '操作过于频繁，请稍后再试'
  if (status >= 500 && status <= 599) return '服务暂时繁忙，请稍后重试'
  if (status >= 400 && status <= 499) return '请求信息有误，请核对后重试'
  return null
}

export function errorFallbackByCode(code?: number | null): string | null {
  if (code == null) return null
  return CODE_FALLBACKS[code] ?? null
}

/**
 * 将底层英文/技术异常、裸业务码与内部字段名净化为面向临床用户的自然中文提示。
 * 不改变业务含义，不误伤临床单号（IP-2026... / EMR-... / RX-...）与医学单位（mmHg、CT 等）。
 */
export function humanizeErrorMessage(
  raw: string | null | undefined,
  code?: number | null,
  fallback = DEFAULT_FALLBACK,
): string {
  const original = (raw ?? '').trim()
  const codeFallback = errorFallbackByCode(code)
  if (!original) {
    return codeFallback ?? fallback
  }

  // 纯英文/浏览器/HTTP/流式/JS 运行时异常优先识别，避免被后续替换误伤
  if (/ECONNABORTED|TimeoutError|\btimeout\b|timed?\s*out/i.test(original)) {
    return '请求超时，请稍后重试'
  }
  if (/Failed to fetch|Network Error|Load failed|ERR_NETWORK|ERR_CONNECTION_REFUSED|NetworkError/i.test(original)) {
    return '网络连接异常，请检查网络或服务状态后重试'
  }
  if (/^\s*(?:AbortError|Aborted|cancel(?:ed|led)|operation was aborted)\s*$/i.test(original)
    || /\bAbortError\b/.test(original)) {
    return '已取消当前请求'
  }
  if (/stream error|no result/i.test(original)) {
    return '智能助手响应异常，请稍后重试'
  }
  if (/外部服务.*HTTP\s*\d{3}/i.test(original)) {
    return '关联外部服务暂不可用，请稍后重试'
  }
  if (/外部服务业务失败\s*code\s*=\s*\d+/i.test(original)) {
    return '关联外部服务处理失败，请稍后重试'
  }
  const httpMatch = /stream failed\s*:\s*(\d{3})/i.exec(original)
    ?? /Request failed with status code\s*(\d{3})/i.exec(original)
    ?? /\bHTTP\s*(\d{3})\b/i.exec(original)
  if (httpMatch) {
    const mapped = httpStatusMessage(Number(httpMatch[1]))
    return mapped ?? fallback
  }
  if (/Unexpected token|JSON\.parse|not valid JSON|SyntaxError|is not valid JSON/i.test(original)) {
    return '数据格式异常，请稍后重试'
  }
  if (/\b(?:TypeError|ReferenceError|RangeError)\b|Cannot read propert|is not a function|undefined is not/i.test(original)) {
    return codeFallback ?? fallback
  }

  // 纯错误码/纯状态常量文本
  if (/^(?:5000\d|5001\d)$/.test(original)) {
    return errorFallbackByCode(Number(original)) ?? fallback
  }
  if (/^\[?IP-\d{3}-\d{3}(?!\d)\]?$/i.test(original)) {
    return codeFallback ?? fallback
  }
  const upperText = original.toUpperCase()
  if (STATUS_CONSTANT_FALLBACKS[upperText]) {
    return codeFallback ?? STATUS_CONSTANT_FALLBACKS[upperText]
  }

  let text = original
  // 剥离开头错误码/追踪码前缀（数字码后必须是明确分隔符，避免截断金额/长编号）
  text = text.replace(/^(?:5000\d|5001\d)(?!\d)(?!\.\d)\s*(?:[：:、，,]|-(?!\d))\s*/, '')
  text = text.replace(/^\[?IP-\d{3}-\d{3}(?!\d)\]?[：:\s-]*/i, '')
  // 去除夹带括号错误码
  text = text.replace(/[（(\[]\s*500[01]\d\s*[）)\]]/g, '')
  text = text.replace(/[（(\[]\s*IP-\d{3}-\d{3}(?!\d)\s*[）)\]]/gi, '')
  text = text.replace(/[（(\[]\s*HTTP\s*\d{3}\s*[）)\]]/gi, '')
  text = text.replace(/[（(\[]?\s*code\s*=\s*\d+\s*[）)\]]?/gi, '')

  // 括号形式字段名：去掉冗余英文括号
  text = text.replace(/[（(]\s*overrideReason\s*[）)]/gi, '放行说明')
  text = text.replace(/[（(]\s*consentDocRef\s*[）)]/gi, '')
  text = text.replace(/[（(]\s*preferredBedId\s*[）)]/gi, '')

  // 跨组接口编号 → 服务中文名
  text = text.replace(/COM-12\s*文件服务/g, '文件服务')
  text = text.replace(/\bCOM-12\b/g, '文件服务')
  text = text.replace(/\bCOM-0[234]\b/g, '患者档案服务')
  text = text.replace(/\bCOM-18\b/g, '身份校验服务')
  text = text.replace(/\bPAY-C0[1-4]\b/g, '缴费服务')
  text = text.replace(/\bLI-CAT-0[12]\b/g, '检查项目目录服务')
  text = text.replace(/\bLI-EXAM-0[1-5]\b/g, '医技检查服务')
  text = text.replace(/\bLI-DRUG-0[1-4]\b/g, '药房服务')

  // 组合状态短语优先于单词替换
  text = text.replace(
    /NEGATIVE\s*(?:[（(]\s*阴性\s*[）)])?\s*或\s*POSITIVE\s*(?:[（(]\s*阳性\s*[）)])?/gi,
    '阴性或阳性',
  )

  // 常见英文校验消息与字段名
  text = text.replace(/\bmust not be blank\b/gi, '不能为空')
    .replace(/\bmust not be null\b/gi, '不能为空')
    .replace(/\bmust not be empty\b/gi, '不能为空')
    .replace(/\bmust be greater than or equal to 0\b/gi, '不能小于 0')
    .replace(/\bmust be greater than 0\b/gi, '必须大于 0')
    .replace(/\bmust be less than or equal to 0\b/gi, '不能大于 0')
    .replace(/\binvalid\b/gi, '格式不正确')
  for (const [pattern, replacement] of FIELD_REPLACEMENTS) {
    text = text.replace(pattern, replacement)
  }

  // 仅清理带明确“错误码”标注的错误码，绝不误删真实金额/床位号等数值
  text = text.replace(/(?:错误码|错误编号|状态码)\s*[：:=\s-]*500[01]\d(?!\d)\s*[：:，,；;\s-]*/g, '')
  text = text.replace(/\bIP-\d{3}-\d{3}(?!\d)\b/gi, '')
  text = text.replace(/[（(]\s*[）)]/g, '')
  text = text.replace(/[ \t]{2,}/g, ' ')
  text = text.replace(/^[：:，,。；;\s-]+/, '').replace(/[：:，,；;\s-]+$/, '').trim()

  if (!text || !hasChinese(text)) {
    return codeFallback ?? fallback
  }
  return text
}

export function toUserErrorMessage(error: unknown, fallback = DEFAULT_FALLBACK): string {
  if (error instanceof ApiError) {
    return humanizeErrorMessage(error.message, error.code, fallback)
  }
  if (error instanceof Error) {
    if (error.name === 'AbortError' || /^(?:Aborted|cancel(?:ed|led))$/i.test(error.message ?? '')) {
      return '已取消当前请求'
    }
    return humanizeErrorMessage(error.message, null, fallback)
  }
  if (typeof error === 'string') {
    return humanizeErrorMessage(error, null, fallback)
  }
  return fallback
}
