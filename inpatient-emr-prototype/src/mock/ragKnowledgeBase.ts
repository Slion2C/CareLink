import type { ClinicalSkill, RagChunk, RagRetrievalHit, RagRetrievalTrace, RagSourceType } from '@/types'

export const CLINICAL_SKILLS: ClinicalSkill[] = [
  {
    id: 'skill-hyperk',
    name: '高钾血症危急值处置 Skill',
    abstract: '当血钾明显升高（≥5.5 或危急值）或出现静脉补钾医嘱时触发，拦截补钾风险并召回电解质复查与心电监护规范。',
    triggerKeywords: ['钾', '高钾', '氯化钾', 'K+', '6.8', '电解质', '心电监护'],
    ragScope: ['GUIDELINE', 'DRUG_KB', 'QC_RULE'],
    topK: 3,
    minScore: 0.35,
  },
  {
    id: 'skill-cap-abx',
    name: '社区获得性肺炎替代抗菌药 Skill',
    abstract: '针对呼吸系统感染且存在青霉素类过敏史或皮试未回传场景，检索喹诺酮类替代方案与交叉过敏禁忌条款。',
    triggerKeywords: ['肺炎', '青霉素', '头孢', '莫西沙星', '左氧氟沙星', '皮试', '过敏', '抗感染'],
    ragScope: ['GUIDELINE', 'DRUG_KB'],
    topK: 3,
    minScore: 0.35,
  },
  {
    id: 'skill-emr-qc',
    name: '住院病历时效与跨源一致性 Skill',
    abstract: '核验首次病程 8h、主治查房 48h、危急值闭环回写以及病程描述与护理生命体征/检验实测值的一致性。',
    triggerKeywords: ['病程', '体温', '发热', '38.5', '38.9', '质控', '审签', '冲突', '归档', '时效'],
    ragScope: ['QC_RULE', 'EMR_HISTORY'],
    topK: 3,
    minScore: 0.3,
  },
  {
    id: 'skill-copd',
    name: 'AECOPD 急性加重路径 Skill',
    abstract: '面向慢性阻塞性肺疾病急性加重住院患者，匹配支气管扩张剂、激素雾化与出院随访指征规范。',
    triggerKeywords: ['COPD', 'AECOPD', '慢阻肺', '气促', '布地奈德', '雾化'],
    ragScope: ['GUIDELINE', 'DRUG_KB'],
    topK: 2,
    minScore: 0.35,
  },
]

export const RAG_KNOWLEDGE_CHUNKS: RagChunk[] = [
  {
    id: 'kb-k-01',
    docTitle: '《高钾血症院内危急值急诊处置规范》',
    sourceType: 'GUIDELINE',
    index: {
      abstract: '血清钾 ≥ 6.0 mmol/L 属于危急值范畴，应立即停用一切静脉/口服含钾制剂，启动持续心电监护并复查电解质。',
      department: '呼吸与危重症医学科',
      icdCodes: ['E87.5'],
      riskTags: ['危急值', '高钾', '高危药'],
      updatedAt: '2026-06-12',
      version: 'v2.4',
    },
    keywords: ['血钾', '高钾', '6.8', '氯化钾', '停用', '心电监护', '电解质', '危急值', 'K+'],
    excerpt: '血清钾 ≥ 6.0 mmol/L（或危急值回报）时，严禁继续执行静脉补钾医嘱；须 15 分钟内完成电话复核与临床签收，立即予心电监护、复查血钾并视 QRS 波群变化评估降钾方案。',
    authority: 0.96,
  },
  {
    id: 'kb-drug-02',
    docTitle: '《医院高危药品双人核对与分级管理制度》',
    sourceType: 'DRUG_KB',
    index: {
      abstract: '高浓度电解质（10% 氯化钾等）属 A 级高警示药品，须经护士校对与双人核对工号签字后方可执行。',
      department: '全院通用',
      riskTags: ['高危药', '双核', '氯化钾'],
      updatedAt: '2026-04-08',
      version: 'v3.1',
    },
    keywords: ['氯化钾', '高危药', '双核', '双人核对', '静脉', '电解质', '浓度', '滴速'],
    excerpt: '10% 氯化钾注射液严禁直接静脉推注，稀释浓度与滴速须符合高警示药品清单要求；执行前须由具备高危双核权限的两名护师核对患者腕带、医嘱及最新血钾值。',
    authority: 0.94,
  },
  {
    id: 'kb-cap-03',
    docTitle: '《中国成人社区获得性肺炎诊断和治疗指南》',
    sourceType: 'GUIDELINE',
    index: {
      abstract: '非重症 CAP 患者合并青霉素类过敏史时，可单药选用呼吸喹诺酮类（莫西沙星或左氧氟沙星）替代 β-内酰胺类。',
      department: '呼吸与危重症医学科',
      icdCodes: ['J18.9'],
      riskTags: ['过敏', '青霉素', 'CAP'],
      updatedAt: '2025-11-20',
      version: 'v2025.2',
    },
    keywords: ['社区获得性肺炎', '肺炎', '青霉素', '过敏', '莫西沙星', '左氧氟沙星', '喹诺酮', '替代', '抗感染'],
    excerpt: '对于需要住院的非重症社区获得性肺炎成人患者，若存在青霉素类严重皮疹或 β-内酰胺类皮试未阴性确认，推荐首选呼吸喹诺酮类（如左氧氟沙星 0.5g qd 或莫西沙星 0.4g qd）静脉序贯治疗。',
    authority: 0.97,
  },
  {
    id: 'kb-drug-04',
    docTitle: '《抗菌药物皮试管理与交叉过敏提示库》',
    sourceType: 'DRUG_KB',
    index: {
      abstract: '需皮试抗菌药在皮试结果未回传（PENDING）或阳性时，系统应硬拦截生成输液任务并提示替代用药。',
      department: '药学部',
      riskTags: ['皮试', '过敏', '头孢', '青霉素'],
      updatedAt: '2026-02-15',
      version: 'v1.9',
    },
    keywords: ['头孢', '头孢哌酮舒巴坦', '青霉素', '皮试', 'PENDING', '交叉过敏', '口头医嘱'],
    excerpt: '头孢菌素类在合并青霉素类皮疹史且皮试结果为 PENDING 时，不得直接放行执行；如属抢救口头医嘱，须在 6 小时内由开立医师补录并完成过敏风险复核。',
    authority: 0.93,
  },
  {
    id: 'kb-qc-05',
    docTitle: '《住院病历书写基本规范（时效与一致性要点）》',
    sourceType: 'QC_RULE',
    index: {
      abstract: '首次病程须入院 8h 内完成，主治首次查房 48h 内完成；病程叙述必须与生命体征及检验源数据一致。',
      department: '质控科',
      riskTags: ['时效', '质控', '冲突', '审签'],
      updatedAt: '2026-01-10',
      version: 'v4.0',
    },
    keywords: ['首次病程', '8小时', '48小时', '体温', '发热', '38.5', '38.9', '跨源冲突', '危急值', '归档'],
    excerpt: '若病程记录正文描述“体温正常、无发热”而护理生命体征单实测 ≥ 37.5℃（如 38.9℃），属于严重跨源事实冲突，审签前必须阻断并修正；危急值处置措施须实时回写病程留痕。',
    authority: 0.95,
  },
  {
    id: 'kb-copd-06',
    docTitle: '《慢性阻塞性肺疾病急性加重（AECOPD）临床路径》',
    sourceType: 'GUIDELINE',
    index: {
      abstract: 'AECOPD 住院患者常规评估支气管扩张剂与吸入激素（布地奈德）雾化治疗，并监测血气及体温变化。',
      department: '呼吸与危重症医学科',
      icdCodes: ['J44.1'],
      riskTags: ['AECOPD', '慢阻肺'],
      updatedAt: '2025-09-01',
      version: 'v1.6',
    },
    keywords: ['COPD', 'AECOPD', '慢阻肺', '气促', '布地奈德', '雾化', '出入量'],
    excerpt: '住院 AECOPD 患者推荐按路径开展支气管扩张剂及雾化吸入糖皮质激素（如布地奈德）治疗，持续监测 SpO2、呼吸频率与痰液性状，病情稳定后评估出院带药与随访。',
    authority: 0.92,
  },
]

function tokenize(text: string): string[] {
  const cleaned = text.toLowerCase().replace(/[，。、；：！？（）()【】\[\]/\s,.;:!?]+/g, ' ')
  const words = cleaned.split(' ').filter((w) => w.length >= 2)
  // 补充常见双字中文滑动片段，方便轻量相似度计算
  const chars = text.replace(/\s+/g, '')
  const bigrams: string[] = []
  for (let i = 0; i < chars.length - 1; i++) {
    bigrams.push(chars.slice(i, i + 2).toLowerCase())
  }
  return Array.from(new Set([...words, ...bigrams]))
}

function calcAbstractOverlap(query: string, text: string): number {
  const qTokens = tokenize(query)
  if (!qTokens.length) return 0
  const target = text.toLowerCase()
  let hit = 0
  for (const t of qTokens) {
    if (target.includes(t)) hit++
  }
  return Math.min(1, hit / Math.max(4, Math.min(qTokens.length, 10)))
}

function calcKeywordScore(query: string, keywords: string[]): number {
  if (!keywords.length) return 0
  const q = query.toLowerCase()
  let matched = 0
  for (const kw of keywords) {
    if (q.includes(kw.toLowerCase())) matched++
  }
  if (matched === 0) return 0
  return Math.min(1, 0.35 + (matched / Math.min(keywords.length, 4)) * 0.65)
}

export function runHierarchicalRag(
  query: string,
  options?: { scope?: RagSourceType[]; topK?: number; minScore?: number; mode?: 'GUIDELINE_RULE' | 'CASE_HISTORY' },
): RagRetrievalTrace {
  const mode = options?.mode ?? 'GUIDELINE_RULE'
  const trimmed = query.trim()
  const totalChunkCount = RAG_KNOWLEDGE_CHUNKS.length
  if (!trimmed) {
    return {
      query: '',
      matchedSkills: [],
      stage1CandidateCount: 0,
      totalChunkCount,
      hits: [],
      degraded: false,
      rerankPending: true,
    }
  }

  // Stage 1: 先读 ClinicalSkill.abstract 与触发词，判断是否相关
  const matchedSkills = CLINICAL_SKILLS.filter((skill) => {
    const kwHit = skill.triggerKeywords.some((k) => trimmed.toLowerCase().includes(k.toLowerCase()))
    const absHit = calcAbstractOverlap(trimmed, `${skill.name} ${skill.abstract}`) >= 0.22
    return kwHit || absHit
  })

  const allowedScopes = new Set<RagSourceType>()
  if (options?.scope?.length) {
    options.scope.forEach((s) => allowedScopes.add(s))
  } else if (matchedSkills.length) {
    matchedSkills.forEach((sk) => sk.ragScope.forEach((s) => allowedScopes.add(s)))
  } else {
    (['GUIDELINE', 'DRUG_KB', 'EMR_HISTORY', 'QC_RULE'] as RagSourceType[]).forEach((s) => allowedScopes.add(s))
  }

  // Stage 1b: 再读每个 Chunk 的 abstract 做粗筛
  const candidates = RAG_KNOWLEDGE_CHUNKS.filter((chunk) => allowedScopes.has(chunk.sourceType))

  // Stage 2: 语义(摘要重叠模拟) + 关键词精确匹配 + 权威度混合打分
  const scored: RagRetrievalHit[] = candidates
    .map((chunk) => {
      const abstractScore = calcAbstractOverlap(trimmed, `${chunk.docTitle} ${chunk.index.abstract}`)
      const keywordScore = calcKeywordScore(trimmed, chunk.keywords)
      const semanticScore = Math.min(
        1,
        calcAbstractOverlap(trimmed, `${chunk.index.abstract} ${chunk.excerpt}`) * 1.15 +
          (keywordScore > 0 ? 0.18 : 0),
      )
      const finalScore = Number(
        (semanticScore * 0.5 + keywordScore * 0.35 + abstractScore * 0.1 + chunk.authority * 0.05).toFixed(2),
      )
      return {
        chunk,
        semanticScore: Number(semanticScore.toFixed(2)),
        keywordScore: Number(keywordScore.toFixed(2)),
        abstractScore: Number(abstractScore.toFixed(2)),
        finalScore,
        rerankScore: undefined, // 预留给后续后端 Cross-Encoder / Reranker 模型
      }
    })
    .sort((a, b) => b.finalScore - a.finalScore)

  const topK = options?.topK ?? (mode === 'CASE_HISTORY' ? 5 : 3)
  // v1.1 双策略：病例/病史 Top-5 不做硬阈值清空；规范/指南保留 minScore 阈值防误导
  if (mode === 'CASE_HISTORY') {
    return {
      query: trimmed,
      matchedSkills,
      stage1CandidateCount: candidates.length,
      totalChunkCount,
      hits: scored.slice(0, topK),
      degraded: false,
      rerankPending: true,
    }
  }

  const minScore = options?.minScore ?? (matchedSkills[0]?.minScore ?? 0.32)
  const hits = scored.filter((h) => h.finalScore >= minScore).slice(0, topK)

  return {
    query: trimmed,
    matchedSkills,
    stage1CandidateCount: candidates.length,
    totalChunkCount,
    hits,
    degraded: hits.length === 0,
    rerankPending: true,
  }
}
