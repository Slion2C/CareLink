# T4-3 住院病历助手 · 设计文档包

> **项目**：AI 智慧云脑诊疗平台 · 住院病历助手（住院域）  
> **任务**：T4-3 云脑诊疗（病历助手）  
> **版本**：v1.0  
> **日期**：2026-12-18  
> **说明**：口头表述中的“病例助手”在本设计包中统一写作“病历助手”，对象是电子病历（EMR）。这份材料是面向团队分工与后续合并的设计文档，不是源码压缩包。  
> **单文件交接**：[T4-3 住院病历助手（住院）交接文档](T4-3_住院病历助手_交接文档.md)（数据库 31 张表、类定义、90 个接口/83 个 Schema、环境与依赖）

## 先看这里

1. 先读 [需求规格说明书](docs/01_住院病历助手_需求规格说明书.docx)，它把 T4-3 的三条功能要求拆成了编号需求，并给出 7 个验收场景与演示脚本。
2. 团队分工、技术栈和合并前先读 [公共与独有边界清单](docs/05_住院病历助手_公共与独有边界清单.docx)：第 2.3 节是技术栈确认摘要，第 3—6 节回答哪张表、哪个接口、哪段页面归谁；完整的 P0/P1/P2 全栈清单一起来看 [技术栈确认与选型说明书](docs/06_住院病历助手_技术栈确认与选型说明书.docx)。
3. 开发前以 [接口设计说明书](docs/03_住院病历助手_接口设计说明书.docx) 和 [数据库设计说明书](docs/02_住院病历助手_数据库设计说明书.docx) 为契约；接口文档第 9 节有 90 个完整端点，第 10 节有 83 个输入/输出 Schema，字段、错误码、幂等键先冻结再写代码。
4. 写代码和答辩前看 [类定义说明书](docs/04_住院病历助手_类定义说明书.docx)，尤其是 EmrRecord、AiGenerationJob 和 AiTool 的约束。

## 文档清单

| 文档 | 内容 | Word | PDF |
|---|---|---|---|
| 01 需求规格说明书 | 范围、角色、流程、功能编号、非功能需求、验收、追踪 | [DOCX](docs/01_住院病历助手_需求规格说明书.docx) | [PDF](docs/01_住院病历助手_需求规格说明书.pdf) |
| 02 数据库设计说明书 | 31 张表、ER 图、状态机、索引、安全、DDL | [DOCX](docs/02_住院病历助手_数据库设计说明书.docx) | [PDF](docs/02_住院病历助手_数据库设计说明书.pdf) |
| 03 接口设计说明书 | 90 个完整端点、83 个输入/输出 Schema、公共依赖、错误码、AI 工具、时序 | [DOCX](docs/03_住院病历助手_接口设计说明书.docx) | [PDF](docs/03_住院病历助手_接口设计说明书.pdf) |
| 04 类定义说明书 | 包结构、聚合、领域服务、应用服务、端口、AI 工具、DTO | [DOCX](docs/04_住院病历助手_类定义说明书.docx) | [PDF](docs/04_住院病历助手_类定义说明书.pdf) |
| 05 公共与独有边界清单 | 归属矩阵、公共依赖、对外能力、合并步骤 | [DOCX](docs/05_住院病历助手_公共与独有边界清单.docx) | [PDF](docs/05_住院病历助手_公共与独有边界清单.pdf) |
| 06 技术栈确认与选型说明书 | 87 项 P0/P1/P2 全栈清单、技术栈全景、实验要求对照、Pinia 等前端组件、确认记录 | [DOCX](docs/06_住院病历助手_技术栈确认与选型说明书.docx) | [PDF](docs/06_住院病历助手_技术栈确认与选型说明书.pdf) |

配套文件：

- [数据库建表脚本](database/inpatient_emr_schema.sql)：MySQL 8，31 张表，`inpatient_emr` schema。
- [图表目录](diagrams/)：12 张 PNG + SVG；SVG 可用浏览器/矢量工具打开，PNG 适合插入 PPT/Word。
- [交付索引（HTML）](00_交付索引.html)：带缩略图和文档链接，可直接在浏览器打开。

## 核心结论

- **定位**：住院域的病历与诊疗流程代理。它把住院申请、床位、责任医生、医嘱、护理任务、病历版本、AI 生成、签名归档、出院与费用项串起来；AI 是辅助，不是自动临床决策。
- **架构**：前端（医生工作站/护士工作站/管理端）→ 共享 API 网关 → `inpatient-emr-service`（Spring Boot 模块化单体）→ `inpatient_emr`；公共域（患者、员工、门诊、药房、LIS/PACS、财务、AI、文件、通知、审计）通过适配器调用，禁止跨库直连。
- **独有数据**：`inpatient_emr` 下的 31 张表，包括住院申请、住院记录、病区床位、床位分配、责任医生、住院医嘱、执行计划、护理任务、病历/版本/证据、签名、归档、AI 任务、工具调用、出院流程、住院费用项。
- **公共依赖**：患者身份/过敏、员工/科室/排班、门诊、药房、LIS/PACS、财务结算、AI 模型与 RAG、对象存储、通知、审计；本模块只存 ID，部分表存必要显示快照。
- **对外能力**：住院摘要、空床、有效医嘱、病历只读、工作量；通过 `/open/inpatient/v1` 提供，需服务 scope 和患者/病区范围校验。
- **安全底线**：AI 只生成 DRAFT；签名必须医生确认；归档由医生确认后调用 `archive_emr_record` 工具；未确认写工具会被拒绝；签名后病历只读，修订生成新版本并重新签名归档。

## 技术栈确认（摘要）

完整选型在 [技术栈确认与选型说明书](docs/06_住院病历助手_技术栈确认与选型说明书.docx)；边界清单 2.3 是面向联调会的摘要表。全量 87 项，分为 P0 主链路 47 项、P1 增强 24 项、P2 选做 16 项。前端基础组件 **Pinia 2、Vue Router 4、Axios、Vite、Element Plus** 均列入 P0，Pinia 负责登录态/权限/当前住院上下文/病历编辑器与 AI 面板 UI 状态。建议基线如下：

| 层次 | 建议基线 | 确认状态 |
|---|---|---|
| 前端 | Vue 3.5 + Vue Router 4 + Pinia 2 + TypeScript 5.7 + Vite 5.4 + Element Plus 2.14 + Axios + VueUse/Day.js + Sass + ECharts 6 | P0；接入形态待确认 |
| 接入 | Spring Cloud Gateway + JWT 校验、限流、请求追踪 | 沿用；统一网关待确认 |
| 后端 | Java 17 + Spring Boot 3.3.6 + Spring Cloud 2023.0.4 + Maven 多模块，`inpatient-emr-service` | 沿用；服务名/包名待统一 |
| 注册配置 | Eureka + Spring Cloud Config（P0 现状）；Nacos（P1 统一候选） | 待确认；两种不双注册 |
| 认证 | Spring Security + JJWT 0.12.6 + RBAC | 沿用 |
| 数据 | MySQL 8 + Spring Data JPA + Flyway，独立 schema `inpatient_emr`；Redis 7；MinIO | 沿用；迁移执行方/前缀待确认 |
| AI | Spring AI 1.0.0-M6 经公共 AI 平台；Chroma 0.5.23；Function Calling + JSON Schema | 模型/限流/超时待确认；MCP 为 P1 |
| 测试/质量 | JUnit 5 + MockMvc + H2 + JaCoCo；Vitest/Playwright；OpenAPI 3 | 沿用；范围待确认 |
| 部署/可观测 | Docker Compose + Nginx + CI；Prometheus/SkyWalking/ELK 为 P1 | 沿用；高阶组件按需启用 |
| P1 增强 | Nacos、Sentinel、Seata、RocketMQ、Redisson、Caffeine、SkyWalking、ELK、Prometheus/Grafana、Testcontainers、Playwright | 可开关、分批接入，不阻塞主流程 |
| P2 选做 | Kubernetes、Flowable/Camunda、Drools、LangChain4j、Whisper/PaddleOCR、Milvus/Qdrant、Three.js、Tiptap | 仅文档/原型，不进本轮验收 |

> P0 负责基础实验和主流程；P1/P2 是加分与演进候选。Eureka 与 Nacos、OpenFeign 与 RestClient 等不要同时启用；确认结果变化时同步更新技术栈说明、接口文档和部署说明。

## 和 T4-3 三条功能要求的对应

| 任务要求 | 落点 |
|---|---|
| 依据医生意图或预设诊疗规则，智能解析并执行个性化诊疗流程 | 意图解析、临床路径/路径项、医生确认、路径任务、医嘱草稿；见需求 `IP-AI-01`～`03`、`IP-ORD-07`，接口“医生意图”，表 `doctor_intent` / `clinical_pathway` / `pathway_item` / `patient_pathway` |
| 综合患者健康数据与处方内容，自动生成符合医学规范的诊疗记录 | 上下文汇聚、模板 Schema、结构化抽取、证据标注、完整性/一致性校验；见需求 `IP-EMR-02`～`06`、`IP-AI-04`～`05` |
| 通过语义理解与结构化抽取自动生成病历，并用 Tool Calling 归档 | 生成任务、AI 工具白名单、签名哈希、确认令牌、归档工具与日志；见需求 `IP-EMR-05`～`09`、`IP-AI-06`，表 `emr_ai_generation` / `ai_tool_call` / `emr_archive` |

## 团队合并时优先确认

1. 技术栈确认：先签认 06 和边界清单 2.3 中的 Eureka+Config/Nacos、前端应用形态、Pinia 状态边界、AI 模型与工具协议、P1/P2 组件范围。
2. 公共域实际服务名与基础路径、JWT/服务间鉴权方式、用户上下文透传。
3. 统一响应体、错误码、分页、时间/金额格式、幂等头 `Idempotency-Key`。
4. 病区/床位资源归属：本文按本模块拥有建模；如果管理端已有统一资源表，则改为适配器接入。
5. 财务/结算边界：本模块生成费用项，财务域是预交金、支付、发票、结算的唯一数据源。
6. AI 平台接口能力：是否支持 function calling / JSON Schema，工具循环和确认令牌如何落在平台侧；默认由住院服务侧托管工具执行器。

更完整的矩阵和步骤见 [公共与独有边界清单](docs/05_住院病历助手_公共与独有边界清单.docx)。

## 使用注意

- 文档中的医疗业务规则、床位策略、演示数据均为教学原型设计，不用于真实诊疗。
- 接口路径和公共域路径中，`/api/inpatient/v1` 由本模块定义；公共域路径为逻辑契约，最终以团队统一清单为准。
- 复杂图为了可读性采用横向整页；Word 中目录为动态域，已更新，若后续改标题可在 Word 中按 `Ctrl+A`、`F9` 更新域。
- 图源在 `diagrams/`，其中的 `.svg` 可直接修改文字/颜色；`.png` 已为高分辨率版本。
- 建表脚本不包含真实患者数据；本地初始化后请使用虚构或已脱敏的演示数据。
