package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.application.port.WardRepository;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.argText;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.containsAny;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.pagePath;
import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.selectedEncounterId;

/**
 * 助手工具注册表：工具定义（描述/角色/关键词/参数 schema/处理函数）与
 * 模型选工具（原生 Function Calling）集中于此，新工具只需 register 一行。
 */
@Component
class AssistantToolRegistry {

    private static final Set<String> OUTPATIENT_TOOLS = Set.of("search_rag_knowledge", "navigate");
    private static final Set<RoleCode> PATIENT_READ_ROLES = Set.of(
            RoleCode.DOCTOR, RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF,
            RoleCode.NURSE, RoleCode.HEAD_NURSE, RoleCode.QC_OFFICER, RoleCode.ADMIN);

    @FunctionalInterface
    interface ToolHandler {
        AssistantChatService.ToolResult handle(AuthenticatedActor actor, String message, AssistantChatService.ChatRequest request, JsonNode args);
    }

    /** 工具注册表条目：新工具只需 register 一行（含参数 schema），主流程不再改。 */
    record ToolDef(String name, String description, Set<RoleCode> roles,
                           List<String> keywords, JsonNode parameters, ToolHandler handler) {
    }

    record SelectedTool(String name, JsonNode args, String content, String callId) {
    }

    record ExecutedToolCall(String name, JsonNode args) {
    }

    private final RagKnowledgeService rag;
    private final AssistantDispatchSupport dispatchSupport;
    private final AssistantConfirmStore confirmStore;
    private final EmrQueryService emrQueries;
    private final AssistantPatientReadTools patientTools;
    private final WardRepository wardRepository;
    private final ObjectMapper objectMapper;
    private final AiPort aiPort;
    private final AssistantModelTracker tracker;

    AssistantToolRegistry(RagKnowledgeService rag,
                          AssistantDispatchSupport dispatchSupport,
                          AssistantConfirmStore confirmStore,
                          EmrQueryService emrQueries,
                          AssistantPatientReadTools patientTools,
                          WardRepository wardRepository,
                          ObjectMapper objectMapper,
                          AiPort aiPort,
                          AssistantModelTracker tracker) {
        this.rag = rag;
        this.dispatchSupport = dispatchSupport;
        this.confirmStore = confirmStore;
        this.emrQueries = emrQueries;
        this.patientTools = patientTools;
        this.wardRepository = wardRepository;
        this.objectMapper = objectMapper;
        this.aiPort = aiPort;
        this.tracker = tracker;
        registerTools();
    }

    ToolDef get(String name) {
        return toolRegistry.get(name);
    }

    Collection<ToolDef> tools() {
        return toolRegistry.values();
    }

    boolean isPatientReadTool(String name) {
        return name != null && PATIENT_READ_TOOLS.contains(name);
    }

    JsonNode emptyArgs() {
        return objectMapper.createObjectNode();
    }

    String resolveEncounterByName(String patientName) {
        return patientTools.resolveEncounterByName(patientName);
    }

    String resolveEncounterByMessage(String message) {
        return patientTools.resolveEncounterByMessage(message);
    }

    /** 工具调用落在请求者权限交集内：默认病区只能取本人授权病区，不取全院首个。 */
    private String defaultWardId(AuthenticatedActor actor) {
        for (String ward : actor.wardIds()) {
            if (ward != null && ward.chars().allMatch(Character::isDigit)) {
                return ward;
            }
        }
        // 授权范围是病区编码时解析为数字 ID，仍只在本人授权范围内
        for (var row : wardRepository.selectList(null)) {
            if (actor.wardIds().contains(row.getWardCode())) {
                return Long.toString(row.getId());
            }
        }
        // 护士病区级读（wardIds 未下发）：默认本地首个 ACTIVE 病区（只读工具）
        if (actor.isNurseWardReader()) {
            for (var row : wardRepository.selectList(null)) {
                if ("ACTIVE".equals(row.getStatus()) && row.getId() != null) {
                    return Long.toString(row.getId());
                }
            }
        }
        return null;
    }


    static final Set<String> PATIENT_READ_TOOLS = Set.of(
            "patient_info", "patient_emr", "patient_orders", "patient_diagnostics", "patient_charges",
            "list_my_patients");
    /** 仅表达“查看”的软查询词：命中患者只读专有短语时让位给患者工具，避免抢走“查看当前有效医嘱”。 */
    static final List<String> SOFT_VIEW_NAV_KEYWORDS = List.of("查看", "查一下", "看看", "看一下");

    /**
     * 关键词降级时区分“查看+页面词”的通用导航与患者只读查询：
     * “查看病历/查看医嘱/查看床位”没有患者只读限定词仍走导航；
     * “查看当前有效医嘱/查看病历摘要/查看检验检查结果/查看患者信息”等含专有短语或限定词时让位给 patient_* 工具。
     */
    boolean hasPatientReadSpecificIntent(String message) {
        if (message == null) return false;
        boolean matchesPatientTool = false;
        boolean matchesSpecificPhrase = false;
        for (ToolDef tool : toolRegistry.values()) {
            if (!PATIENT_READ_TOOLS.contains(tool.name())) continue;
            for (String keyword : tool.keywords()) {
                if (!message.contains(keyword)) continue;
                matchesPatientTool = true;
                if (keyword.length() >= 3) {
                    matchesSpecificPhrase = true;
                }
            }
        }
        if (!matchesPatientTool) return false;
        return matchesSpecificPhrase
                || containsAny(message, "患者", "病人", "过敏", "当前", "有效", "摘要", "结果", "信息");
    }

    /** 构建 Function Calling 参数 schema：字段名 -> [类型, 说明, 枚举值...] */
    private JsonNode schema(String... fields) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");
        for (String field : fields) {
            String[] parts = field.split("\\|", -1);
            ObjectNode prop = props.putObject(parts[0]);
            prop.put("type", "string");
            if (parts.length > 1) prop.put("description", parts[1]);
            if (parts.length > 2 && !parts[2].isBlank()) {
                ArrayNode enumNode = prop.putArray("enum");
                for (String value : parts[2].split(",")) enumNode.add(value.trim());
            }
        }
        root.put("additionalProperties", false);
        return root;
    }

    private JsonNode patientSchema(String... extra) {
        String[] base = {"patientName|用户提到的患者姓名/患者编号/住院号；未选患者时用户直接提到患者也必须填入以便自动解析，不要要求用户先选患者；未提到则省略"};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return schema(all);
    }


    private final Map<String, ToolDef> toolRegistry = new LinkedHashMap<>();

    private void registerTools() {
        // 既有导航/预填优先级保持高于患者只读工具，患者只读工具高于宽泛 RAG 关键词
        register(new ToolDef("draft_emr_record",
                "当医生想把刚问询/查房得知的病情变化、好转情况或临床记录写进病历、新建病程记录或病历草稿时调用；只整理草稿并返回确认卡供医生核对编辑，不直接落库也不自动签名，医生确认后才以 DRAFT 写入。草稿只能写进会话已选患者：未选患者时要求先选患者，指定患者与已选患者不一致时拒绝并提示重新选择，绝不串患者写入",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR),
                List.of("写进病历", "写入病历", "记入病历", "写病程", "记病程", "写份病历", "写一份病历", "病历草稿", "新建病历"),
                schema("patientName|用户提到的患者姓名/患者编号/住院号；必须与已选患者一致，不一致将被拒绝，未选患者时也不能据此自动落笔",
                        "recordType|文书类型|DAILY_COURSE,FIRST_COURSE,ADMISSION",
                        "content|根据医生原话整理的客观病情与诊疗记录正文，不得编造未提及数据"),
                (actor, message, request, args) -> AssistantEmrDraftSupport.prepareDraft(
                        actor, message, selectedEncounterId(request), argText(args, "patientName"),
                        argText(args, "recordType"), argText(args, "content"), confirmStore, emrQueries)));
        register(new ToolDef("navigate",
                "用户想去某个系统页面时调用，包括隐含意图：带我去/看看/去…看看/回首页/办出院/质控怎么样，以及没有给出具体内容的“我想开医嘱”“新病人入院”（只表达要去做事、没给医嘱内容或患者信息时跳到对应页面）；支持页面：医嘱、床位、病历、护理、交接/危急值、出院、质控、入院、问诊、门诊、配置、个人信息、首页。已给出具体医嘱内容用 prefill_orders，已给出患者编号/诊断用 prefill_admission；若用户想把病情/查房记录写进病历或新建病历草稿，必须用 draft_emr_record，不要用本工具",
                Set.of(), List.of("打开", "跳转", "进入", "去", "看看", "看一下", "带我", "我想", "我要", "回", "到", "查一下", "查看", "切换", "转到"),
                schema("page|目标页面|orders,beds,emr,nursing,handover,discharge,qc,admissions,consultation,consultations,outpatient,config,profile,home"),
                (actor, message, request, args) -> {
            String target = pagePath(argText(args, "page"));
            if (target == null) target = AssistantNavigationSupport.resolve(message);
            if (target != null && !AssistantNavigationSupport.allowed(target, actor)) {
                return new AssistantChatService.ToolResult(AssistantNavigationSupport.restrictedMessage(actor), null, null);
            }
            return new AssistantChatService.ToolResult(target == null ? "没找到对应页面，你可以说打开医嘱、床位、病历、护理、交接班等。"
                    : "已为你打开" + AssistantNavigationSupport.label(target) + "，请直接在该页面继续操作。", null, target);
        }));
        register(new ToolDef("prefill_admission",
                "从自然语言提取“患者+4 位以上数字”的患者编号与“诊断…”后的初步诊断，跳转入院申请页并预填新建入院申请表（form=admission-create、patientId、preliminaryDiagnosisName、admissionReason）；不直接提交，需医生在页面确认后提交",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR),
                List.of("入院申请", "收住院"),
                schema("patientId|患者编号", "diagnosis|初步诊断"),
                (actor, message, request, args) -> {
            String patientId = argText(args, "patientId");
            if (patientId == null) {
                java.util.regex.Matcher patientMatcher = java.util.regex.Pattern.compile("患者\\s*(\\d{4,})").matcher(message);
                patientId = patientMatcher.find() ? patientMatcher.group(1) : "";
            }
            String diagnosis = argText(args, "diagnosis");
            if (diagnosis == null) {
                diagnosis = message.replaceAll(".*诊断[是为：:]?", "").trim();
                if (diagnosis.equals(message.trim()) || diagnosis.length() > 40) diagnosis = "";
            }
            return new AssistantChatService.ToolResult(
                    "已根据讨论整理入院申请" + (patientId.isEmpty() ? "" : "（患者 " + patientId + "）")
                            + (diagnosis.isEmpty() ? "" : "，初步诊断：" + diagnosis)
                            + "。点下方按钮跳转入院申请页，内容会自动填入，确认后提交。",
                    new AssistantChatService.Action("prefill", "/admissions", "跳转并填入入院申请",
                            Map.of("form", "admission-create", "patientId", patientId,
                                    "preliminaryDiagnosisName", diagnosis, "admissionReason", message)),
                    "/admissions");
        }));
        register(new ToolDef("prefill_orders",
                "仅当用户已给出具体医嘱内容（药名/剂量/频次/检验项目等）时调用，将整段原文预填到住院医嘱页的批量解析框（form=batch-orders、batchText=原话），由医嘱页调用意图解析生成草稿；不直接创建、提交或执行医嘱，需医生确认",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR),
                List.of("开医嘱", "开立医嘱", "开立"),
                schema("orderText|用户给出的具体医嘱内容原文"),
                (actor, message, request, args) -> {
            return new AssistantChatService.ToolResult(
                    "已记录医嘱内容。点下方按钮跳转住院医嘱页，内容会自动填入批量开医嘱框，解析确认后生成草稿。",
                    new AssistantChatService.Action("prefill", "/orders", "跳转并填入医嘱",
                            Map.of("form", "batch-orders", "batchText",
                                    argText(args, "orderText") == null ? message : argText(args, "orderText"))),
                    "/orders");
        }));
        register(new ToolDef("prefill_discharge",
                "用户要为某位患者办理出院/出院结算时调用，跳转出院页并选中该患者（form=discharge-select、encounterId）；不直接结算，需医生在页面核对后办理",
                Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF, RoleCode.DOCTOR, RoleCode.NURSE, RoleCode.HEAD_NURSE),
                List.of("办出院", "出院结算"),
                patientSchema(),
                (actor, message, request, args) -> {
            String dischargePatientName = argText(args, "patientName");
            AssistantPatientReadTools.EncounterResolution dischargeResolution =
                    patientTools.resolveEncounter(dischargePatientName);
            if (dischargePatientName != null && !dischargeResolution.resolved()) {
                // 同名多命中/近名：列候选请确认，不预填任一患者办理出院
                return AssistantChatService.ToolResult.clarification(dischargeResolution.clarificationReply());
            }
            if (dischargePatientName == null) {
                AssistantChatService.ToolResult mismatch =
                        patientTools.mentionedPatientMismatch(message, request);
                if (mismatch != null) return mismatch;
            }
            String encounter = dischargeResolution.encounterId();
            if (encounter == null) encounter = selectedEncounterId(request);
            return new AssistantChatService.ToolResult(
                    encounter == null
                            ? "点下方按钮跳转出院页，选择患者后办理。"
                            : "已定位该患者。点下方按钮跳转出院页并选中，核对后办理结算。",
                    new AssistantChatService.Action("prefill", "/discharge", "跳转出院页",
                            Map.of("form", "discharge-select", "encounterId", encounter == null ? "" : encounter)),
                    "/discharge");
        }));
        register(new ToolDef("prefill_qc_return",
                "质控员要退回某份病历时调用，跳转质控页、定位该患者病历并预填退回原因（form=qc-return、patientName、reason）；不直接退回，需质控员在弹窗确认",
                Set.of(RoleCode.QC_OFFICER),
                List.of("质控退回", "退回病历"),
                schema("patientName|病历所属患者姓名/编号", "reason|退回原因"),
                (actor, message, request, args) -> {
            String reason = argText(args, "reason") == null ? message : argText(args, "reason");
            String patientName = argText(args, "patientName");
            String confirmToken = null;
            String confirmSummary = null;
            String targetRecordId = "";
            AssistantPatientReadTools.EncounterResolution qcResolution =
                    patientTools.resolveEncounter(patientName);
            if (patientName != null && !qcResolution.resolved()) {
                // 同名多命中/近名：列候选请确认，不对任一患者病历发退回确认令牌
                return AssistantChatService.ToolResult.clarification(qcResolution.clarificationReply());
            }
            if (patientName == null) {
                AssistantChatService.ToolResult mismatch =
                        patientTools.mentionedPatientMismatch(message, request);
                if (mismatch != null) return mismatch;
            }
            String encounterId = qcResolution.encounterId();
            if (encounterId != null) {
                try {
                    var records = emrQueries.listInpatient(encounterId, null, null, null, null, 1, 20).items();
                    // 最新一份按病历统一临床序取首条，不能只比日期（同日顺序会反）。
                    var target = records.stream()
                            .filter(record -> "SIGNED".equals(record.status()) || "ARCHIVED".equals(record.status()))
                            .min(com.carelink.inpatient.application.emr.EmrRecordOrdering.dtoComparator())
                            .orElse(null);
                    if (target != null) {
                        targetRecordId = target.recordId();
                        confirmToken = confirmStore.issue(actor, "qc-return", Map.of(
                                "recordId", target.recordId(), "reason", reason,
                                "version", String.valueOf(target.version()),
                                "expectedStatus", target.status()));
                        confirmSummary = "退回" + (patientName == null ? "该患者" : patientName)
                                + "的病历「" + (target.title() == null ? target.recordType() : target.title())
                                + "」" + (target.recordDate() == null ? "" : "（" + target.recordDate() + "）")
                                + "，原因：" + reason;
                    }
                } catch (RuntimeException ignored) {
                }
            }
            return new AssistantChatService.ToolResult(
                    confirmToken != null
                            ? "已整理退回信息。可在下方直接确认退回，或跳转质控页查看病历详情。"
                            : "已整理退回信息。点下方按钮跳转质控页，退回原因会自动填入，确认后退回。",
                    new AssistantChatService.Action("prefill", "/qc", "跳转质控页",
                            Map.of("form", "qc-return",
                                    "patientName", patientName == null ? "" : patientName,
                                    "recordId", targetRecordId,
                                    "encounterId", encounterId == null ? "" : encounterId,
                                    "reason", reason), confirmToken, confirmSummary),
                    confirmToken != null ? null : "/qc");
        }));
        register(new ToolDef("patient_info",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）的基本信息、住院号/在院状态、入院诊断、病区/房间/床位位置、主管医护编号、过敏状态与过敏项、护理级别与病情分期（最新护理评估的级别名/分期/生效日期/评估人，无评估时回退住院记录当前级别并注明未评估分期），并提供临床概览：最新生命体征（来源病历体格检查文本，非实时监护）、近期病情变化/病历摘要、当前执行中有效医嘱与用药、检验检查条目（含来源与是否核实）及危急值；用户只问护理级别/分期等单一方面时填 aspect 只答该方面，问概览或未明确则省略 aspect；仅返回已授权脱敏数据，未记录项明确提示，不替代床旁评估与医生判断",
                PATIENT_READ_ROLES,
                List.of("患者信息", "基本信息", "过敏信息", "过敏状态", "过敏史", "床位", "病区", "病房",
                        "住在哪", "住哪", "哪个床", "床号", "住院号", "住院位置", "主管医生", "管床医生",
                        "生命体征", "体征", "体温", "血压", "心率", "脉搏", "呼吸", "血氧", "病情",
                        "严重程度", "病情变化", "临床概览", "危急值",
                        "护理级别", "护理分期", "分期"),
                patientSchema("aspect|用户问的方面，未明确或问概览则省略|location,allergy,vitals,diagnosis,staff,medications,diagnostics,critical,progress,care_level"),
                (actor, message, request, args) -> {
            AssistantPatientReadTools.PatientTarget target = patientTools.resolvePatientTarget(request, args);
            if (target.errorReply() != null) return AssistantChatService.ToolResult.clarification(target.errorReply());
            return patientTools.patientInfo(actor, message, target.request(), args);
        }));
        register(new ToolDef("patient_emr",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）最近 5 份非 VOID 电子病历（含住院与门诊，草稿/待签/已签名/已归档状态）的日期、类型、状态和脱敏摘要（每条最多 220 字）；完整病历需到电子病历页查看，不返回完整原文",
                PATIENT_READ_ROLES,
                List.of("病历摘要", "病历", "病史", "病程", "入院记录", "既往史"),
                patientSchema(),
                (actor, message, request, args) -> {
            AssistantPatientReadTools.PatientTarget target = patientTools.resolvePatientTarget(request, args);
            if (target.errorReply() != null) return AssistantChatService.ToolResult.clarification(target.errorReply());
            return patientTools.patientEmrSummary(actor, message, target.request());
        }));
        register(new ToolDef("patient_orders",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）执行中的医嘱：医嘱类型、项目名称、执行计划总数与各状态计数；不包含草稿、待校对、已驳回、已停止、已完成、已取消医嘱",
                PATIENT_READ_ROLES,
                List.of("有效医嘱", "当前医嘱", "医嘱", "用药", "执行单"),
                patientSchema(),
                (actor, message, request, args) -> {
            AssistantPatientReadTools.PatientTarget target = patientTools.resolvePatientTarget(request, args);
            if (target.errorReply() != null) return AssistantChatService.ToolResult.clarification(target.errorReply());
            return patientTools.patientActiveOrders(actor, message, target.request());
        }));
        register(new ToolDef("patient_diagnostics",
                "读取指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）的检验/检查结果条目：项目名称、来源标签 sourceLabel、是否已核实 verified，并附未核实风险提示；同时返回当前住院记录最近危急值记录（项目/结果/参考范围/来源/状态），不返回报告原文与数值计算结论（危急值原文除外）",
                PATIENT_READ_ROLES,
                List.of("检验检查", "检查结果", "检验结果", "检验", "检查", "化验"),
                patientSchema(),
                (actor, message, request, args) -> {
            AssistantPatientReadTools.PatientTarget target = patientTools.resolvePatientTarget(request, args);
            if (target.errorReply() != null) return AssistantChatService.ToolResult.clarification(target.errorReply());
            return patientTools.patientDiagnostics(actor, message, target.request());
        }));
        register(new ToolDef("patient_charges",
                "只读查询指定患者（当前选中患者，或按 patientName 姓名/患者编号/住院号在本人有权访问患者中解析，未选患者也可直接查询）的住院费用汇总：费用总额、自付金额、可报销金额、待确认拆分金额、已结算/待结算金额与按费用分类汇总，并标注医保类型（未知时明确为未知，不默认自费）；仅汇总已记账费用，不生成费用、不提交结算、不办理缴费；用户只问自付/报销/总额/分类等单一方面时填 aspect 只答该方面，问概览或未明确则省略 aspect",
                PATIENT_READ_ROLES,
                List.of("费用", "自付", "报销", "多少钱", "账单", "结算金额"),
                patientSchema("aspect|用户问的方面，未明确或问概览则省略|total,self_pay,reimbursable,pending,categories"),
                (actor, message, request, args) -> {
            AssistantPatientReadTools.PatientTarget target = patientTools.resolvePatientTarget(request, args);
            if (target.errorReply() != null) return AssistantChatService.ToolResult.clarification(target.errorReply());
            return patientTools.patientCharges(message, target.request(), args);
        }));
        register(new ToolDef("list_my_patients",
                "查询当前登录人有权访问的在院患者列表（患者姓名、患者编号、住院号、病区/床位、入院诊断、在院状态），用于回答“我有哪些患者/我的患者/患者列表/管床患者/我管的病人”等列表问题；不用于查询某个患者详情（详情用 patient_info/patient_emr/patient_orders/patient_diagnostics/patient_charges）；无患者时明确说明，最多返回 20 条并标注总数与截断",
                PATIENT_READ_ROLES,
                List.of("我的患者", "我有哪些患者", "患者列表", "管床患者", "我管的病人", "住院患者", "我的病人"),
                schema(),
                (actor, message, request, args) -> patientTools.listMyPatients()));
        register(new ToolDef("nurse_assignment_recommendation",
                "仅护士长可用；派工指派：用户指定护士姓名时必须按指定护士派工（校验其在本病区护士列表中，不在则拒绝并列出可选护士），未指定才根据当前病区候选护士待执行任务数、已完成数与工作量点数推荐；任务可按 taskId 或 taskDescription 指定匹配未分派任务，指定任务不存在时拒绝并列出未分派任务，未指定任务时取计划时间最早一项并明示。给出聊天内确认卡（确认后直接指派，也可跳转护理工作台预填派工 form=nurse-assign、nurseId、nurseName、taskId、comment）；需护士长确认后才生效",
                Set.of(RoleCode.HEAD_NURSE), List.of("派工", "分配", "派给谁", "排班"),
                schema("nurseName|用户明确指定的护士姓名；未指定则省略，不要填推荐结果",
                        "nurseId|用户明确指定的护士编号；未指定则省略",
                        "taskId|用户明确指定的护理任务编号；未指定则省略",
                        "taskDescription|用户指定的待派工任务内容/标题；未指定具体任务则省略"),
                (actor, message, request, args) ->
                        dispatchSupport.handle(actor, message, args, defaultWardId(actor))));
        register(new ToolDef("search_rag_knowledge",
                "检索本地 RAG 知识库中的诊疗规范、药品知识与过敏交叉反应；命中时仅返回规范标题/摘要列表并提醒结合患者过敏史与医生判断，未命中时返回知识库状态并建议查说明书/咨询药师；不生成处方、不替代过敏与相互作用校验",
                Set.of(), List.of("过敏", "规范", "指南", "交叉"),
                schema("query|检索关键词，如药名/过敏原/规范主题"),
                (actor, message, request, args) -> {
            String query = argText(args, "query");
            var retrieval = rag.retrieve(query == null ? message : query, null, null);
            if (retrieval.guidelines().isEmpty()) {
                String ragStatus = retrieval.status() != null
                        && "TIMEOUT".equals(retrieval.status().name())
                        ? "规范检索超时，已降级" : "未命中相关规范";
                return new AssistantChatService.ToolResult("知识库未检索到相关规范（" + ragStatus + "），请查阅药品说明书或咨询药学部。", null, null);
            }
            StringBuilder sb = new StringBuilder("知识库依据：");
            retrieval.guidelines().forEach(hit -> sb.append("《").append(hit.title()).append("》"));
            return new AssistantChatService.ToolResult(sb.append("。具体处置请结合患者过敏史与医嘱审查结论。").toString(), null, null);
        }));
    }

    private void register(ToolDef tool) {
        toolRegistry.put(tool.name(), tool);
    }

    boolean toolAllowed(ToolDef tool, AuthenticatedActor actor) {
        if (actor != null && actor.isOutpatientWorkstation() && !OUTPATIENT_TOOLS.contains(tool.name())) {
            return false;
        }
        return tool.roles().isEmpty() || tool.roles().stream().anyMatch(actor::hasRole);
    }

    SelectedTool aiSelectTool(AuthenticatedActor actor, String message, String encounterId,
                                    List<AiPort.AiToolMessage> toolHistory) {
        // 原生 Function Calling：工具带参数 schema，模型选工具并传参
        try {
            var nativeResponse = aiPort.toolCall(new AiPort.AiToolCallRequest(
                    TraceContext.currentTraceId(), AiPort.InpatientAiScene.EMR_CHAT, message,
                    toolRegistry.values().stream()
                            .filter(tool -> toolAllowed(tool, actor))
                            .map(tool -> new AiPort.AiToolDefinition(tool.name(), tool.description(), tool.parameters()))
                            .toList(), toolHistory));
            if (nativeResponse != null) {
                tracker.noteModelUsed(nativeResponse.modelVersion());
                String tool = nativeResponse.toolName();
                if (tool == null || tool.isBlank()) {
                    return new SelectedTool("none", null, nativeResponse.content(), null);
                }
                return toolRegistry.containsKey(tool)
                        ? new SelectedTool(tool, nativeResponse.arguments(), null, nativeResponse.toolCallId()) : null;
            }
        } catch (RuntimeException ignored) {
            // 原生协议不可用，降级结构化输出/规则
        }
        return null;
    }
}
