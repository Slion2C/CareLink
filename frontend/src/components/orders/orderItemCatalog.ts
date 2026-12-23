export type OrderItemType = 'DRUG' | 'LAB' | 'EXAM' | 'TREATMENT' | 'NURSING' | 'BED' | 'CONSULT'

export const ORDER_ITEM_TYPES: readonly OrderItemType[] = [
  'DRUG',
  'LAB',
  'EXAM',
  'TREATMENT',
  'NURSING',
  'BED',
  'CONSULT',
]

export const ORDER_ITEM_TYPE_LABELS: Record<OrderItemType, string> = {
  DRUG: '药品',
  LAB: '检验',
  EXAM: '检查',
  TREATMENT: '治疗',
  NURSING: '护理',
  BED: '床位',
  CONSULT: '会诊',
}

export function orderItemTypeLabel(type: string): string {
  return (ORDER_ITEM_TYPE_LABELS as Record<string, string>)[type] ?? type
}

export interface OrderItemTemplate {
  itemCode: string
  itemName: string
  aliases: string[]
  itemType: OrderItemType
  routeCode: string
  frequencyCode: string
  unit: string
  unitPrice: number
  durationDays: number
  highRisk: boolean
  skinTestRequired: boolean
}

export interface OrderItemCompletion {
  itemType: OrderItemType
  itemName: string
  itemCode: string
  routeCode: string
  frequencyCode: string
  unit: string
  unitPrice: number
  durationDays: number
  highRisk: boolean
  skinTestRequired: boolean
  source: 'catalog' | 'heuristic' | 'none'
}

export const ORDER_ITEM_CATALOG: readonly OrderItemTemplate[] = [
  {
    itemCode: 'XY-TB101',
    itemName: '注射用头孢呋辛钠',
    aliases: ['头孢呋辛', '头孢呋辛钠'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'BID',
    unit: '支',
    unitPrice: 18.5,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-ASP102',
    itemName: '阿司匹林肠溶片',
    aliases: ['阿司匹林', '拜阿司匹灵', '肠溶阿司匹林'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'QD',
    unit: '片',
    unitPrice: 0.35,
    durationDays: 30,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-OME103',
    itemName: '奥美拉唑肠溶胶囊',
    aliases: ['奥美拉唑', '洛赛克'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'QD',
    unit: '粒',
    unitPrice: 1.8,
    durationDays: 14,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-MET104',
    itemName: '盐酸二甲双胍片',
    aliases: ['二甲双胍', '格华止'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'BID',
    unit: '片',
    unitPrice: 0.42,
    durationDays: 30,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-HEP105',
    itemName: '低分子肝素钙注射液',
    aliases: ['低分子肝素', '低分子肝素钙'],
    itemType: 'DRUG',
    routeCode: 'SC',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 32,
    durationDays: 7,
    highRisk: true,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-BUD106',
    itemName: '吸入用布地奈德混悬液',
    aliases: ['布地奈德', '普米克令舒', '布地奈德混悬液'],
    itemType: 'DRUG',
    routeCode: 'INH',
    frequencyCode: 'BID',
    unit: '支',
    unitPrice: 15,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-PIP107',
    itemName: '注射用哌拉西林钠他唑巴坦钠',
    aliases: ['哌拉西林他唑巴坦', '哌拉西林', '特治星'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'TID',
    unit: '支',
    unitPrice: 48,
    durationDays: 7,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-LEV108',
    itemName: '左氧氟沙星氯化钠注射液',
    aliases: ['左氧氟沙星', '可乐必妥'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '瓶',
    unitPrice: 36,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-NS109',
    itemName: '0.9%氯化钠注射液',
    aliases: ['生理盐水', '0.9%氯化钠注射液'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '瓶',
    unitPrice: 4.5,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-GS110',
    itemName: '5%葡萄糖注射液',
    aliases: ['葡萄糖注射液', 'GS', '5%葡萄糖注射液'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '瓶',
    unitPrice: 5.2,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-AMO111',
    itemName: '阿莫西林胶囊',
    aliases: ['阿莫西林', '羟氨苄青霉素'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'TID',
    unit: '粒',
    unitPrice: 0.6,
    durationDays: 7,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-IBU112',
    itemName: '布洛芬缓释胶囊',
    aliases: ['布洛芬', '芬必得'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'BID',
    unit: '粒',
    unitPrice: 0.8,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-NIF113',
    itemName: '硝苯地平控释片',
    aliases: ['硝苯地平', '拜新同'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'QD',
    unit: '片',
    unitPrice: 1.2,
    durationDays: 30,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-INS114',
    itemName: '门冬胰岛素注射液',
    aliases: ['门冬胰岛素', '诺和锐'],
    itemType: 'DRUG',
    routeCode: 'SC',
    frequencyCode: 'TID',
    unit: '支',
    unitPrice: 65,
    durationDays: 30,
    highRisk: true,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-H115',
    itemName: '盐酸奥司他韦胶囊',
    aliases: ['奥司他韦', '达菲'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'BID',
    unit: '粒',
    unitPrice: 12,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-DEX116',
    itemName: '地塞米松磷酸钠注射液',
    aliases: ['地塞米松', '氟美松'],
    itemType: 'DRUG',
    routeCode: 'IVP',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 2.5,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-FUR117',
    itemName: '呋塞米注射液',
    aliases: ['呋塞米', '速尿'],
    itemType: 'DRUG',
    routeCode: 'IVP',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 3.2,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-CRO118',
    itemName: '注射用头孢曲松钠',
    aliases: ['头孢曲松', '头孢曲松钠'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'BID',
    unit: '支',
    unitPrice: 25,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-INS119',
    itemName: '甘精胰岛素注射液',
    aliases: ['甘精胰岛素', '来得时'],
    itemType: 'DRUG',
    routeCode: 'SC',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 80,
    durationDays: 30,
    highRisk: true,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-CAG120',
    itemName: '葡萄糖酸钙注射液',
    aliases: ['葡萄糖酸钙'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 6,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  // ---- 检验 LAB ----
  {
    itemCode: 'LAB-CBC',
    itemName: '血常规',
    aliases: ['血象', '血细胞分析', 'CBC'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 25,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'LAB-URINE',
    itemName: '尿常规',
    aliases: ['尿液分析', '尿检'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 15,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'LAB-LFT',
    itemName: '肝功能',
    aliases: ['肝功', 'LFT'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 60,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'LAB-RFT',
    itemName: '肾功能',
    aliases: ['肾功', 'RFT'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 50,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'LAB-ELEC',
    itemName: '电解质',
    aliases: ['电解质四项', '生化电解质'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 40,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'LAB-COAG',
    itemName: '凝血功能',
    aliases: ['凝血四项', '凝血', 'PT/APTT'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 55,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'LAB-ABG',
    itemName: '血气分析',
    aliases: ['血气', '动脉血气'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 70,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'LAB-GLU',
    itemName: '血糖',
    aliases: ['空腹血糖', '末梢血糖', 'GLU'],
    itemType: 'LAB',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '项',
    unitPrice: 10,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  // ---- 检查 EXAM ----
  {
    itemCode: 'EXAM-CT-CHEST',
    itemName: '胸部CT',
    aliases: ['胸CT', 'CT胸部', '胸部 CT'],
    itemType: 'EXAM',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 260,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'EXAM-ECG',
    itemName: '心电图',
    aliases: ['ECG', '心电'],
    itemType: 'EXAM',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 45,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'EXAM-US-ABD',
    itemName: '腹部超声',
    aliases: ['腹部B超', 'B超', '腹部彩超'],
    itemType: 'EXAM',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 120,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'EXAM-MRI-HEAD',
    itemName: '头颅MRI',
    aliases: ['头颅核磁', '颅脑MRI', '脑MRI'],
    itemType: 'EXAM',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 580,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'EXAM-XRAY-CHEST',
    itemName: '胸部X线',
    aliases: ['胸片', '胸部DR', 'X线胸片'],
    itemType: 'EXAM',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 80,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'EXAM-GASTRO',
    itemName: '胃镜',
    aliases: ['胃镜检查', '电子胃镜'],
    itemType: 'EXAM',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 320,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  // ---- 治疗 TREATMENT ----
  {
    itemCode: 'TREAT-O2',
    itemName: '低流量吸氧',
    aliases: ['吸氧', '低流量给氧'],
    itemType: 'TREATMENT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 20,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'TREAT-NEB',
    itemName: '雾化吸入治疗',
    aliases: ['雾化吸入', '雾化治疗', '雾化'],
    itemType: 'TREATMENT',
    routeCode: '',
    frequencyCode: 'BID',
    unit: '次',
    unitPrice: 30,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'TREAT-MON',
    itemName: '心电监护',
    aliases: ['监护', 'ECG监护'],
    itemType: 'TREATMENT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '日',
    unitPrice: 80,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'TREAT-WOUND',
    itemName: '伤口换药',
    aliases: ['换药', '清创换药'],
    itemType: 'TREATMENT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 35,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'TREAT-CATH',
    itemName: '留置导尿',
    aliases: ['导尿', '留置尿管'],
    itemType: 'TREATMENT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '次',
    unitPrice: 50,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  // ---- 护理 NURSING ----
  {
    itemCode: 'NURS-L1',
    itemName: '一级护理',
    aliases: ['特级护理', 'I级护理', '一级护理费'],
    itemType: 'NURSING',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '日',
    unitPrice: 40,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'NURS-L2',
    itemName: '二级护理',
    aliases: ['II级护理', '二级护理费'],
    itemType: 'NURSING',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '日',
    unitPrice: 30,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'NURS-L3',
    itemName: '三级护理',
    aliases: ['III级护理', '三级护理费'],
    itemType: 'NURSING',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '日',
    unitPrice: 20,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'NURS-ORAL',
    itemName: '口腔护理',
    aliases: ['口腔清洁'],
    itemType: 'NURSING',
    routeCode: '',
    frequencyCode: 'BID',
    unit: '次',
    unitPrice: 15,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'NURS-PRESS',
    itemName: '压疮护理',
    aliases: ['压疮', '防压疮'],
    itemType: 'NURSING',
    routeCode: '',
    frequencyCode: 'BID',
    unit: '次',
    unitPrice: 25,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'NURS-TURN',
    itemName: '翻身拍背',
    aliases: ['翻身', '拍背', '叩背'],
    itemType: 'NURSING',
    routeCode: '',
    frequencyCode: 'TID',
    unit: '次',
    unitPrice: 15,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  // ---- 床位 BED ----
  {
    itemCode: 'BED-STD',
    itemName: '普通床位费',
    aliases: ['床位费', '普通床位'],
    itemType: 'BED',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '床日',
    unitPrice: 60,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'BED-ICU',
    itemName: '重症监护床位费',
    aliases: ['ICU床位费', '重症床位'],
    itemType: 'BED',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '床日',
    unitPrice: 180,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'BED-EXTRA',
    itemName: '加床床位费',
    aliases: ['加床费', '加床'],
    itemType: 'BED',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '床日',
    unitPrice: 40,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  // ---- 会诊 CONSULT ----
  {
    itemCode: 'CONSULT-CARD',
    itemName: '心内科会诊',
    aliases: ['心内会诊', '心血管会诊'],
    itemType: 'CONSULT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '科',
    unitPrice: 80,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'CONSULT-RESP',
    itemName: '呼吸内科会诊',
    aliases: ['呼吸科会诊', '呼吸会诊'],
    itemType: 'CONSULT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '科',
    unitPrice: 80,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'CONSULT-GS',
    itemName: '普外科会诊',
    aliases: ['外科会诊', '普外会诊'],
    itemType: 'CONSULT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '科',
    unitPrice: 80,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'CONSULT-NEURO',
    itemName: '神经内科会诊',
    aliases: ['神内会诊', '神经科会诊'],
    itemType: 'CONSULT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '科',
    unitPrice: 80,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'CONSULT-PHARM',
    itemName: '临床药师会诊',
    aliases: ['药师会诊', '药学门诊'],
    itemType: 'CONSULT',
    routeCode: '',
    frequencyCode: 'QD',
    unit: '科',
    unitPrice: 60,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
]

function normalize(value: string | null | undefined): string {
  return (value ?? '').trim().toLowerCase()
}

function matchRank(template: OrderItemTemplate, keyword: string): number {
  const name = normalize(template.itemName)
  const code = normalize(template.itemCode)
  const aliases = template.aliases.map(normalize)
  if (keyword === name || keyword === code || aliases.includes(keyword)) {
    return 0
  }
  if (name.startsWith(keyword) || code.startsWith(keyword)
    || aliases.some((alias) => alias.startsWith(keyword))) {
    return 1
  }
  if (name.includes(keyword) || code.includes(keyword)
    || aliases.some((alias) => alias.includes(keyword))) {
    return 2
  }
  return -1
}

export function suggestOrderItems(
  keyword: string,
  limit = 8,
  itemType?: OrderItemType,
): OrderItemTemplate[] {
  const normalized = normalize(keyword)
  if (!normalized || limit <= 0) {
    return []
  }
  return ORDER_ITEM_CATALOG
    .map((template, index) => ({ template, index, rank: matchRank(template, normalized) }))
    .filter((entry) => entry.rank >= 0 && (!itemType || entry.template.itemType === itemType))
    .sort((left, right) => left.rank - right.rank || left.index - right.index)
    .slice(0, limit)
    .map((entry) => entry.template)
}

function completionFromTemplate(template: OrderItemTemplate): OrderItemCompletion {
  return {
    itemType: template.itemType,
    itemName: template.itemName,
    itemCode: template.itemCode,
    routeCode: template.routeCode,
    frequencyCode: template.frequencyCode,
    unit: template.unit,
    unitPrice: template.unitPrice,
    durationDays: template.durationDays,
    highRisk: template.highRisk,
    skinTestRequired: template.skinTestRequired,
    source: 'catalog',
  }
}

function emptyCompletion(itemType?: OrderItemType): OrderItemCompletion {
  return {
    itemType: itemType ?? 'DRUG',
    itemName: '',
    itemCode: '',
    routeCode: '',
    frequencyCode: '',
    unit: '',
    unitPrice: 0,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
    source: 'none',
  }
}

function includesAny(text: string, needles: readonly string[]): boolean {
  return needles.some((needle) => text.includes(needle))
}

function stableBase36Hash(value: string): string {
  let hash = 2166136261
  for (let index = 0; index < value.length; index += 1) {
    hash ^= value.charCodeAt(index)
    hash = Math.imul(hash, 16777619)
  }
  return (hash >>> 0).toString(36).toUpperCase()
}

function inferRouteCode(name: string): string {
  if (includesAny(name, ['皮下', '胰岛素', '肝素'])) return 'SC'
  if (includesAny(name, ['雾化', '吸入'])) return 'INH'
  if (includesAny(name, ['静推', '静脉推注'])) return 'IVP'
  if (includesAny(name, ['肌注', '肌内'])) return 'IM'
  if (includesAny(name, ['舌下', '含服'])) return 'SL'
  if (includesAny(name, ['注射液', '注射用', '静滴', '静脉滴注', '输液', '氯化钠', '葡萄糖'])) return 'IVGTT'
  if (includesAny(name, ['口服', '片', '胶囊', '颗粒', '混悬', '糖浆', '肠溶', '缓释', '控释'])) return 'PO'
  return 'PO'
}

function inferFrequencyCode(name: string): 'QD' | 'BID' | 'TID' | 'QOD' {
  if (includesAny(name, ['雾化', '吸入'])) return 'BID'
  if (includesAny(name, ['注射液', '注射用', '头孢', '青霉素', '二甲双胍', '奥司他韦'])) return 'BID'
  if (includesAny(name, ['阿莫西林', '布洛芬', '甲硝唑'])) return 'TID'
  if (name.includes('隔日')) return 'QOD'
  return 'QD'
}

function inferItemType(name: string): OrderItemType {
  const upper = name.toUpperCase()
  if (name.includes('会诊')) return 'CONSULT'
  if (name.includes('床位')) return 'BED'
  if (includesAny(name, ['护理', '巡视', '翻身', '拍背', '压疮', '导管维护'])) return 'NURSING'
  if (includesAny(name, ['吸氧', '雾化治疗', '换药', '清创', '导尿', '灌肠', '穿刺', '理疗', '心电监护', '治疗'])) {
    return 'TREATMENT'
  }
  if (includesAny(upper, ['CT', '磁共振', 'MRI', '超声', '心电图', '胃镜', '肠镜', 'X线', '胸片', '影像', '检查'])) {
    return 'EXAM'
  }
  if (includesAny(name, [
    '血常规', '尿常规', '生化', '凝血', '血气', '培养', '心肌酶',
    '肝功能', '肾功能', '电解质', '血糖', '化验', '检验',
  ])) {
    return 'LAB'
  }
  return 'DRUG'
}

function inferUnit(name: string, itemType: OrderItemType): string {
  if (itemType === 'LAB' || itemType === 'EXAM') return '项'
  if (itemType === 'TREATMENT' || itemType === 'NURSING') return '次'
  if (itemType === 'BED') return '床日'
  if (itemType === 'CONSULT') return '科'
  if (includesAny(name, ['注射液', '注射用', '雾化'])) return '支'
  if (name.includes('片')) return '片'
  if (name.includes('胶囊')) return '粒'
  if (name.includes('颗粒')) return '袋'
  return '瓶'
}

export function completeOrderItem(
  keyword: string,
  limit = 8,
  itemType?: OrderItemType,
): OrderItemCompletion {
  const trimmed = (keyword ?? '').trim()
  if (!trimmed) {
    return emptyCompletion(itemType)
  }
  const normalized = trimmed.toLowerCase()
  const candidates = itemType
    ? ORDER_ITEM_CATALOG.filter((template) => template.itemType === itemType)
    : ORDER_ITEM_CATALOG
  const exact = candidates.find((template) => {
    const name = template.itemName.toLowerCase()
    const code = template.itemCode.toLowerCase()
    return name === normalized
      || code === normalized
      || template.aliases.some((alias) => alias.toLowerCase() === normalized)
  })
  if (exact) {
    return completionFromTemplate(exact)
  }
  const prefix = candidates.find((template) => {
    const name = template.itemName.toLowerCase()
    const code = template.itemCode.toLowerCase()
    return name.startsWith(normalized)
      || code.startsWith(normalized)
      || template.aliases.some((alias) => alias.toLowerCase().startsWith(normalized))
  })
  if (prefix) {
    return completionFromTemplate(prefix)
  }
  const fallback = suggestOrderItems(trimmed, 1, itemType)[0]
  if (fallback) {
    return completionFromTemplate(fallback)
  }
  const effectiveType = itemType ?? inferItemType(trimmed)
  const isDrug = effectiveType === 'DRUG'
  const routeCode = isDrug ? inferRouteCode(trimmed) : ''
  const frequencyCode = inferFrequencyCode(trimmed)
  return {
    itemType: effectiveType,
    itemName: trimmed,
    itemCode: `ORD-${stableBase36Hash(trimmed)}`,
    routeCode,
    frequencyCode,
    unit: inferUnit(trimmed, effectiveType),
    unitPrice: 0,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: isDrug ? includesAny(trimmed, ['青霉素', '头孢', '皮试']) : false,
    source: 'heuristic',
  }
}
