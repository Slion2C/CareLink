# T4-3 住院病历助手 · 设计文档包

> **项目**：AI 智慧云脑诊疗平台 · 住院病历助手（住院域 + 门诊/住院双轨电子病历与医生问病）  
> **任务**：T4-3 云脑诊疗（病历助手）  
> **版本**：v2.0（三组联合设计全量落地：48 张表 / 150 个三组联合契约接口全部实现，含 `H-02b` 共 151 个业务端点）  
> **日期**：2026-12-21  
> **说明**：口头表述中的“病例助手”在本设计包中统一写作“病历助手”，对象是电子病历（EMR）。这份材料是面向团队分工与后续合并的设计文档，不是源码压缩包。  
> **单文件交接**：[T4-3 住院病历助手（住院）交接文档](T4-3_住院病历助手_交接文档.md) ｜ [v2.0 三组联合对齐说明](docs/T4-3_v2_0_三组联合对齐说明.md)（数据库 **48 张表**、**150 个接口**、过敏史主域与沈李/余组跨组契约）  
> **契约与迁移**：[前后端契约与业务规则定稿](docs/T4-3_v1_1_前后端契约与业务规则定稿.md) ｜ [v1.4 医生问病定稿设计](docs/T4-3_v1_4_医生问病流程设计草案.md) ｜ [v1.1 迁移](database/inpatient_emr_v1_1_migration.sql) ｜ [v1.2 主键迁移](database/inpatient_emr_v1_2_id_convention.sql) ｜ [v1.3 联合设计迁移](database/inpatient_emr_v1_3_joint_migration.sql) ｜ [v1.4 迁移](database/inpatient_emr_v1_4_migration.sql) ｜ [v2.0 三组联合迁移](database/inpatient_emr_v2_0_three_group_migration.sql)  
> **现状（2026-12-27）**：当前代码已增至 **58 张表 / 180 个业务端点 / Flyway V1～V20**（Phase 2～5 增量 + V12～V20 幂等并发/在院防重生成列/AI 生成租约/导出与补偿 Outbox/DB 审计日志 + ArchUnit 11/11 全硬规则与全仓零超千行类 + 李组《04_检查项目可开状态接口修改说明》对齐 + 真实 MySQL 8.0/Redis 7 容器实跑通过）；下文 48 表 / 150 契约接口（含 `H-02b` 共 151 业务端点）为 v2.0 基线口径，增量见 [T4-3 变更说明](docs/T4-3_变更说明_2026-12-24.md) §8～§10。
> **统一技术栈**：[T4-3_统一技术栈.md](docs/T4-3_统一技术栈.md)（2026-12-20 确认；已对齐三组联合设计 v2.0 总体技术基线）

## 先看这里

1. 先读 [需求规格说明书](docs/01_住院病历助手_需求规格说明书.docx)，它把 T4-3 的三条功能要求拆成了编号需求，并给出 7 个验收场景与演示脚本。
2. 团队分工、技术栈和合并前先读 [v2.0 三组联合对齐说明](docs/T4-3_v2_0_三组联合对齐说明.md) 与 [公共与独有边界清单](docs/05_住院病历助手_公共与独有边界清单.docx)：前者给出三组 95 表 / 317 接口与沈组 48 表 / 150 接口最新边界，后者第 2.3 节是技术栈确认摘要；完整的 P0/P1/P2 全栈清单一起来看 [技术栈确认与选型说明书](docs/06_住院病历助手_技术栈确认与选型说明书.docx)。
3. 开发前以 [v2.0 三组联合对齐说明](docs/T4-3_v2_0_三组联合对齐说明.md)、[单文件交接文档](T4-3_住院病历助手_交接文档.md)、[数据库建表脚本](database/inpatient_emr_schema.sql)（**v2.0 全量 48 张表**）与 [前后端契约与业务规则定稿](docs/T4-3_v1_1_前后端契约与业务规则定稿.md) 为基线契约；v2.0 共 **48 张表**（UTC、服务生成 ID）、**150 个三组联合契约接口**（Wave 0～Wave 7 已全量实现，另含 Wave 5 本地补充只读查询 `H-02b` 共 **151 个业务端点**，已由 `ThreeGroupV2ReleaseAuditContractTest` 精确锁定）、**103 个基础 Schema** 与 **12 个受控 AI 工具**；当前 6 份 Word/PDF 规格说明书（`docs/01~06_*.docx/.pdf`）与 `docs_txt/` 已于 **2026-12-27** 基于最新工程（58 张表 / 180 业务端点 / Flyway `V1`～`V20`）统一重生成至 **v2.1**。字段、错误码、幂等键先冻结再写代码。
4. 写代码和答辩前看 [类定义说明书](docs/04_住院病历助手_类定义说明书.docx)，尤其是 EmrRecord、AiGenerationJob 和 AiTool 的约束。

## 文档清单

| 文档 | 内容 | Word | PDF |
|---|---|---|---|
| 01 需求规格说明书 | v2.1（2026-12-27）：三组联合 11 角色/7 核心角色、双轨病历与问病、门诊检查/处方/过敏主域、14 工作区、临床红线与容器实跑验收 | [DOCX](docs/01_住院病历助手_需求规格说明书.docx) | [PDF](docs/01_住院病历助手_需求规格说明书.pdf) |
| 02 数据库设计说明书 | v2.1（2026-12-27）：58 张业务表（Flyway V1～V20）、全量字段字典、ER 图、状态机、V17 活跃住院唯一约束与幂等/Outbox/审计 | [DOCX](docs/02_住院病历助手_数据库设计说明书.docx) | [PDF](docs/02_住院病历助手_数据库设计说明书.pdf) |
| 03 接口设计说明书 | v2.1（2026-12-27）：27 控制器 203 HTTP 映射（180 业务端点）、三组跨组契约（余/李/沈）、12 受控 AI 工具、整数错误码 50001～50012 | [DOCX](docs/03_住院病历助手_接口设计说明书.docx) | [PDF](docs/03_住院病历助手_接口设计说明书.pdf) |
| 04 类定义说明书 | v2.1（2026-12-27）：40 包 / 451 生产 Java 类、Wave 1～4B 协作者拆分、20 应用端口、ArchUnit 11/11 全硬规则零冻结 | [DOCX](docs/04_住院病历助手_类定义说明书.docx) | [PDF](docs/04_住院病历助手_类定义说明书.pdf) |
| 05 公共与独有边界清单 | v2.1（2026-12-27）：三组归属矩阵（58/34/13 表）、过敏史主写归沈组（SH-EMR-01）、双向接口、Redis 降级与合库门禁 | [DOCX](docs/05_住院病历助手_公共与独有边界清单.docx) | [PDF](docs/05_住院病历助手_公共与独有边界清单.pdf) |
| 06 技术栈确认与选型说明书 | v2.1（2026-12-27）：核对 pom.xml/package.json 实际版本、P0/P1/P2 落地、前端瘦身与后端重构实测、MySQL 8 + Redis 7 基线 | [DOCX](docs/06_住院病历助手_技术栈确认与选型说明书.docx) | [PDF](docs/06_住院病历助手_技术栈确认与选型说明书.pdf) |

配套文件：

- [数据库建表脚本](database/inpatient_emr_schema.sql)：MySQL 8，v2.0 全量 **48 张表**，`inpatient_emr` schema；主键服务生成、时间 UTC、已对齐三组联合设计（含住院 39 表 + 门诊检查/处方/签到/过敏史 9 表）。
- [v2.0 三组联合增量迁移](database/inpatient_emr_v2_0_three_group_migration.sql)：对应 Flyway `V5`，从 v1.4 的 39 张表增量升级至 **48 张表**（`S1～S10`）。
- [v2.0 三组联合对齐说明](docs/T4-3_v2_0_三组联合对齐说明.md)：三组 95 表 / 317 接口归属、沈组新增 30 个接口、过敏史归沈组 `SH-EMR-01`、`COM-18`/`PAY-C04`/李组 `LI-*` 契约与 Wave 7 路线图。
- [v1.1 数据库增量迁移](database/inpatient_emr_v1_1_migration.sql)：从 v1.0 的 31 张表增量升级到 38 张表。
- [v1.2 主键生成迁移](database/inpatient_emr_v1_2_id_convention.sql)：从 v1.1 的 AUTO_INCREMENT 切换到服务生成 ID。
- [v1.3 联合设计增量迁移](database/inpatient_emr_v1_3_joint_migration.sql)：从 v1.2 增量对齐 `source_registration_id`、`insurance_type` 可空、`pay_order_no`/`payer_user_id`、`file_id`、`PENDING_UPLOAD` 及批次唯一索引。
- [v1.4 增量迁移](database/inpatient_emr_v1_4_migration.sql)：从 v1.3 增量汇总 Flyway `V2`～`V4`，升级至 39 张表（新增 `consultation_record`、`emr_record` 双轨字段、`emr_ai_generation`/`ai_context_snapshot` 可空 `encounter_id` 与问诊关联、`inpatient_encounter` 索引）。
- [前后端契约与业务规则定稿](docs/T4-3_v1_1_前后端契约与业务规则定稿.md)：v1.4 同步更新，覆盖枚举、7 角色 RBAC、业务规则与支付边界。
- [v1.4 医生问病流程设计（定稿）](docs/T4-3_v1_4_医生问病流程设计草案.md)：模块 M（`M-01`～`M-04`）、`G-09`、12 个受控工具与 `EMR_GENERATION` 白名单定稿说明。
- [统一技术栈](docs/T4-3_统一技术栈.md)：2026-12-20 确认的完整技术栈基线。
- [纯文本检索镜像](docs_txt/)：01～06 说明书纯文本镜像（已于 2026-12-27 随 v2.1 Word/PDF 全量同步重生成）。
- [图表目录](diagrams/)：12 张 PNG + SVG（`01_系统架构图` 已同步 v2.1 58 表/双轨过敏/Redis 7 降级口径）；SVG 可用浏览器/矢量工具打开，PNG 适合插入 PPT/Word。
- [交付索引（HTML）](00_交付索引.html)：带缩略图和文档链接，可直接在浏览器打开。

## 核心结论

- **定位**：住院域与门诊/住院双轨电子病历的诊疗流程代理。它把医生问病（模块 M）、住院申请、床位、责任医生、医嘱、护理任务、病历版本、AI 生成、签名归档、出院与费用项串起来；AI 是辅助，不是自动临床决策。
- **架构**：前端（医生工作站/护士工作站/管理端）→ 共享 API 网关 → `inpatient-emr-service`（Spring Boot 模块化单体）→ `inpatient_emr`；公共域（患者、员工、门诊、药房、LIS/PACS、财务、AI、文件、通知、审计）通过适配器调用，禁止跨库直连。
- **独有数据**：`inpatient_emr` 下的 **48 张表**（v2.0 全量），包括 v1.4 既有 39 张表（住院申请、住院记录、病区床位、床位分配、责任医生、住院医嘱、执行计划、护理任务、病历/版本/证据、签名、归档、AI 任务、工具调用、出院流程、住院费用项、危急值、病区布局、责任分区、病历冲突、RAG 文档与技能、医生问病 `consultation_record`）以及 v2.0 三组联合新增 9 张表（门诊检查 `exam_order`/`exam_request`/`exam_check_in`、门诊处方 `prescription`/`prescription_item`/`pharmacy_check_in`、患者过敏史主域 `allergy_profile`/`patient_allergy`/`allergy_event`）。
- **公共依赖**：余组提供患者档案与本人关系校验（`COM-02`～`04`/`COM-18`）、员工/科室/医护、挂号来源、公共模拟缴费（`PAY-C01`～`04`）、公共 AI、受控文件与站内通知；李组提供检查/检验项目与执行、药品目录/库存/相互作用与药房发药（`/internal/li/v1`）；**患者过敏史主域自 v2.0 起归沈组主写并经 `SH-EMR-01` 对外提供（原 `COM-13` 下线）**。本模块跨组只存逻辑 ID 与必要快照。
- **对外能力**：住院摘要、空床、有效医嘱、病历只读、工作量；通过 `/open/inpatient/v1` 提供，需服务 scope 和患者/病区范围校验。
- **安全底线**：AI 只生成 DRAFT；签名必须医生确认；归档由医生确认后调用 `archive_emr_record` 工具；未确认写工具会被拒绝；签名后病历只读，修订生成新版本并重新签名归档。

## 技术栈确认（摘要）

完整选型在 [技术栈确认与选型说明书](docs/06_住院病历助手_技术栈确认与选型说明书.docx) 和 [统一技术栈](docs/T4-3_统一技术栈.md)；边界清单 2.3 是面向联调会的摘要表。全量 87 项，前端基础组件 **Pinia 2、Vue Router 4、Axios、Vite、Element Plus** 均列入 P0，Pinia 负责登录态/权限/当前住院上下文/病历编辑器与 AI 面板 UI 状态。统一基线如下：

| 层次 | 建议基线 | 确认状态 |
|---|---|---|
| 前端 | Vue 3.5 + Vue Router 4 + Pinia 2 + TypeScript 5.7 + Vite 5.4 + Element Plus 2.14 + Axios + VueUse/Day.js + Sass + ECharts 6 | 已确认；接入形态待确认 |
| 接入 | Spring Cloud Gateway + Nacos + OpenFeign + JWT 校验、限流、请求追踪 | 已确认 |
| 后端 | Java 21 + Spring Boot 3.3.6 + Spring Cloud 2023.0.4 + Maven 多模块，`inpatient-emr-service` | 已确认；服务名/包名待统一 |
| 注册配置 | Nacos Discovery + Config（Spring Cloud Alibaba BOM） | 已确认；Eureka 仅历史说明 |
| 认证 | Spring Security + JJWT 0.12.6 + RBAC | 沿用 |
| 数据 | MySQL 8 + MyBatis-Plus + Flyway + HikariCP，独立 schema `inpatient_emr`；UTC；服务生成 ID；Redis 7；MinIO；OpenPDF | 已确认；迁移执行方/前缀待确认 |
| AI | Spring AI 1.0.0-M6 经公共 AI 平台；Qwen + Chroma 0.5.23；Function Calling + JSON Schema + SSE | 技术与模型栈已确认；模型/限流/超时待平台确认；MCP 为 P1 |
| 测试/质量 | JUnit 5 + MockMvc + H2 + JaCoCo；Vitest/Playwright；OpenAPI 3 | 沿用；范围待确认 |
| 部署/可观测 | Docker Compose + Nginx + CI；Prometheus/SkyWalking/ELK 为 P1 | 沿用；高阶组件按需启用 |
| P1 增强 | Sentinel、Seata、RocketMQ（可选）、Redisson、Caffeine、SkyWalking、ELK、Prometheus/Grafana、Testcontainers、Playwright、Whisper | 可开关、分批接入，不阻塞主流程 |
| P2 选做 | Kubernetes、Flowable/Camunda、Drools、LangChain4j、PaddleOCR、Milvus/Qdrant、Three.js、Tiptap | 仅文档/原型，不进本轮验收 |

> P0 负责基础实验和主流程；P1/P2 是加分与演进候选。Nacos 取代 Eureka+Config，OpenFeign 取代默认 RestClient，MyBatis-Plus 取代 JPA 写模型；支付事件使用 outbox，SSE 用于 AI/问病流式输出；确认结果变化时同步更新技术栈说明、接口文档和部署说明。

## 和 T4-3 三条功能要求的对应

| 任务要求 | 落点 |
|---|---|
| 依据医生意图或预设诊疗规则，智能解析并执行个性化诊疗流程 | 意图解析、临床路径/路径项、医生确认、路径任务、医嘱草稿；见需求 `IP-AI-01`～`03`、`IP-ORD-07`，接口“医生意图”，表 `doctor_intent` / `clinical_pathway` / `pathway_item` / `patient_pathway` |
| 综合患者健康数据与处方内容，自动生成符合医学规范的诊疗记录 | 上下文汇聚、模板 Schema、结构化抽取、证据标注、完整性/一致性校验；见需求 `IP-EMR-02`～`06`、`IP-AI-04`～`05` |
| 通过语义理解与结构化抽取自动生成病历，并用 Tool Calling 归档 | 生成任务、AI 工具白名单、签名哈希、确认令牌、归档工具与日志；见需求 `IP-EMR-05`～`09`、`IP-AI-06`，表 `emr_ai_generation` / `ai_tool_call` / `emr_archive` |

## 团队合并时优先确认（已对齐三组联合设计 v2.0 基线）

1. **已冻结项（以 `upstream/yu` `docs/三组联合设计/` 与 `upstream/li` `项目规划/li-shen统一_*.md` 为准）**：
   - 技术栈：Nacos、OpenFeign、MyBatis-Plus、UTC、服务生成 ID、SSE、OpenPDF、outbox 已确认。
   - 统一响应与错误码：`ApiResponse.code` 为整数（成功 `200`，沈组失败码 `50001`～`50012`，映射原 `IP-*`）；请求追踪 `X-Request-Id`→`traceId`；写操作幂等头 `Idempotency-Key`（1～64 字符，24 小时去重）。
   - 跨组公共接口：余组患者/本人校验 `COM-02`～`04`/`COM-18`、科室/医护 `COM-01`/`COM-05`～`09`/`COM-14`～`16`、通知 `COM-10`、受控文件 `COM-11`/`COM-12`/`COM-17`、挂号来源 `R026`/`R035`、公共模拟缴费 `PAY-C01`～`04`、公共 AI `AI-001`/`AI-002`；李组医技与药房 `/internal/li/v1` 12 个接口（`LI-CAT-01/02`、`LI-EXAM-01～05`、`LI-AI-01`、`LI-DRUG-01～04`）；沈组对李组开放 `/internal/shen/v1` 8 个接口（含取代原 `COM-13` 的权威过敏史接口 `SH-EMR-01`）。
   - 数据归属：住院全链、双轨 EMR/问病、门诊检查/处方/签到及**患者过敏史主域**共 48 张表归沈组；认证/患者档案/挂号/公共模拟缴费/通知/文件共 34 表归余组；医技执行与药房发药共 13 表归李组；跨组只存逻辑 ID 或明确快照。
2. **待继续推进与联调确认项**：
   - 住院服务调用公共接口的短期受信服务上下文签发配置（网关/服务鉴权）。
   - 7 个住院 AI 场景（`EMR_GENERATION`、`DOCTOR_INTENT`、`INPATIENT_DOCTOR_RANK`、`PATHWAY_RECOMMEND`、`ORDER_REVIEW`、`HANDOVER_SUMMARY`、`EMR_CHAT`）的样例与验收条件，以及跨组 RAG 检索协议。
   - Wave 7A～7D 新增 30 个接口与余组（`COM-18`/`PAY-C04`/候诊队列）、李组（`/internal/li/v1` 与 `/internal/shen/v1`）的 `joint` 联调环境验收。
   - 预交金、真实医保试算、渠道回调、部分退费与自动对账作为后续演进项，不在首期模拟缴费契约内。

更完整的矩阵和步骤见 [公共与独有边界清单](docs/05_住院病历助手_公共与独有边界清单.docx)。

## 使用注意

- 文档中的医疗业务规则、床位策略、演示数据均为教学原型设计，不用于真实诊疗。
- 接口路径和公共域路径中，`/api/inpatient/v1` 由本模块定义；公共域路径为逻辑契约，最终以团队统一清单为准。
- 复杂图为了可读性采用横向整页；Word 中目录为动态域，已更新，若后续改标题可在 Word 中按 `Ctrl+A`、`F9` 更新域。
- 图源在 `diagrams/`，其中的 `.svg` 可直接修改文字/颜色；`.png` 已为高分辨率版本。
- 建表脚本不包含真实患者数据；本地初始化后请使用虚构或已脱敏的演示数据。
