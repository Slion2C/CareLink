package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.nursing.NurseAssignmentRecommendService;
import com.carelink.inpatient.application.nursing.NursingQueryService;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.mapper.WardMapper;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.argText;

/**
 * 护士派工：指定护士优先（校验在本病区护士列表，不在则拒绝并列出可选），
 * 未指定才走工作量推荐；指定任务按编号/描述匹配未分派任务，
 * 指定不存在则拒绝并列出未分派任务，未指定才取最早一项并明示。
 * 确认后才指派，聊天内确认令牌一次性、服务端重新校验。
 */
public final class AssistantDispatchSupport {

    private final NurseAssignmentRecommendService nurseRecommend;
    private final NursingQueryService nursingQueries;
    private final WardMapper wardMapper;
    private final StaffPort staffPort;
    private final AssistantConfirmStore confirmStore;

    public AssistantDispatchSupport(NurseAssignmentRecommendService nurseRecommend,
                                    NursingQueryService nursingQueries,
                                    WardMapper wardMapper,
                                    StaffPort staffPort,
                                    AssistantConfirmStore confirmStore) {
        this.nurseRecommend = nurseRecommend;
        this.nursingQueries = nursingQueries;
        this.wardMapper = wardMapper;
        this.staffPort = staffPort;
        this.confirmStore = confirmStore;
    }

/** 未分派且状态可分派（与 NursingRules.ASSIGNABLE 一致）的任务，按计划时间升序。 */
private java.util.List<com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask>
        unassignedAssignableTasks(String wardId, String date) {
    return nursingQueries.list(wardId, date, null, null, null, 1, 100).items().stream()
            .filter(task -> task.assignedNurseId() == null || task.assignedNurseId().isBlank())
            .filter(task -> java.util.Set.of("PENDING", "ASSIGNED", "DELAYED")
                    .contains(task.status() == null ? "" : task.status()))
            .toList();
}


/**
 * 派工：指定护士优先（校验在本病区护士列表，不在则拒绝并列出可选），
 * 未指定才走工作量推荐；指定任务按编号/描述匹配未分派任务，
 * 指定不存在则拒绝并列出未分派任务，未指定才取最早一项并明示。
 */
public AssistantChatService.ToolResult handle(
        AuthenticatedActor actor, String message, JsonNode args, String wardId) {
    var result = wardId == null
            ? new NurseAssignmentRecommendService.Recommendation("RULE", List.of())
            : nurseRecommend.recommend(wardId, null, null, message);
    List<NurseAssignmentRecommendService.Candidate> wardNurses =
            wardNurseCandidates(wardId, result.candidates());
    String specifiedNurse = argText(args, "nurseName");
    String specifiedNurseId = argText(args, "nurseId");
    if (specifiedNurse == null && specifiedNurseId == null) {
        specifiedNurse = specifiedNurseFromMessage(message, wardNurses);
    }
    boolean designated = specifiedNurse != null || specifiedNurseId != null;
    String wantedNurse = specifiedNurse;
    NurseAssignmentRecommendService.Candidate chosen = null;
    if (designated) {
        chosen = wardNurses.stream()
                .filter(c -> specifiedNurseId != null
                        ? specifiedNurseId.equals(c.nurseId())
                        : wantedNurse.equals(c.nurseName()))
                .findFirst().orElse(null);
        if (chosen == null) {
            String wanted = specifiedNurse != null ? specifiedNurse : "编号 " + specifiedNurseId;
            return new AssistantChatService.ToolResult("指定护士「" + wanted + "」不在本病区护士列表中，未派工。"
                    + (wardNurses.isEmpty()
                            ? "当前病区暂无可选护士数据。"
                            : "本病区可选护士：" + nurseOptionsText(wardNurses)
                                    + "。请从中指定一位，或不指定由系统推荐。"),
                    null, null);
        }
    } else {
        if (result.candidates().isEmpty()) {
            return new AssistantChatService.ToolResult("当前病区暂无护士工作量数据，无法推荐派工。"
                    + (wardNurses.isEmpty() ? ""
                            : "如需指定派工，本病区可选护士：" + nurseOptionsText(wardNurses) + "。"),
                    null, null);
        }
        chosen = result.candidates().get(0);
    }
    String chosenName = chosen.nurseName() == null ? "护士" : chosen.nurseName();
    String comment = designated
            ? "护士长指定派工：" + chosenName + "（待执行 " + chosen.taskPending() + " 项）"
            : "AI 推荐：" + String.join("；", chosen.reasons());

    // 任务选择：指定编号/描述必须命中未分派任务，命中不了拒绝而不是拿第一项凑数
    String specifiedTaskId = argText(args, "taskId");
    String specifiedTaskText = specifiedTaskText(argText(args, "taskDescription"), message);
    List<com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask> unassignedList =
            List.of();
    com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask task = null;
    int matchedCount = 0;
    boolean taskQueryFailed = false;
    try {
        unassignedList = unassignedAssignableTasks(wardId, null);
        if (unassignedList.isEmpty()) {
            // 今日无未分派时再看明日已生成的待分派任务，避免确认卡整日不可用
            unassignedList = unassignedAssignableTasks(wardId,
                    java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                            .plusDays(1).toString());
        }
        if (specifiedTaskId != null) {
            task = unassignedList.stream()
                    .filter(t -> specifiedTaskId.equals(t.taskId()))
                    .findFirst().orElse(null);
            matchedCount = task == null ? 0 : 1;
        } else if (specifiedTaskText != null) {
            List<com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask> matched =
                    matchTasks(unassignedList, specifiedTaskText);
            matchedCount = matched.size();
            task = matched.isEmpty() ? null : matched.get(0);
        } else {
            task = unassignedList.isEmpty() ? null : unassignedList.get(0);
            matchedCount = unassignedList.size();
        }
    } catch (RuntimeException ex) {
        taskQueryFailed = true;
    }
    if (!taskQueryFailed && (specifiedTaskId != null || specifiedTaskText != null) && task == null) {
        String wanted = specifiedTaskId != null ? "编号 " + specifiedTaskId : "「" + specifiedTaskText + "」";
        return new AssistantChatService.ToolResult("未找到指定的未分派任务" + wanted + "，未派工。"
                + (unassignedList.isEmpty()
                        ? "当前没有未分派的待派任务。"
                        : "当前未分派任务：" + taskOptionsText(unassignedList)
                                + "。请按任务标题或编号重新指定。"),
                null, null);
    }
    String confirmToken = null;
    String confirmSummary = null;
    if (task != null) {
        confirmToken = confirmStore.issue(actor, "nurse-assign", Map.of(
                "taskId", task.taskId(), "nurseId", chosen.nurseId(),
                "shiftCode", task.shiftCode() == null ? "DAY" : task.shiftCode(),
                "comment", comment, "version", String.valueOf(task.version()),
                "summary", "派工：" + task.title()));
        confirmSummary = "将任务「" + task.title() + "」"
                + (task.plannedAt() == null ? "" : "（" + task.plannedAt().toLocalDate() + "）")
                + "指派给 " + chosenName + "（待执行 " + chosen.taskPending() + " 项）"
                + (designated ? "，为护士长指定护士" : "")
                + (specifiedTaskText != null && matchedCount > 1
                        ? "。同类未分派任务共 " + matchedCount
                                + " 项，此为计划时间最早一项，可指定任务编号改派其他项"
                        : specifiedTaskId == null && specifiedTaskText == null
                                && unassignedList.size() > 1
                                ? "。当前共 " + unassignedList.size()
                                        + " 项未分派任务，此为计划时间最早一项，可跳转护理页查看全部"
                                : "");
    }
    String head = designated
            ? "按指定派给 " + chosenName + "（待执行 " + chosen.taskPending()
                    + " 项，工作量点数 " + chosen.workloadPoints() + "）。"
            : "建议派给 " + chosenName + "（待执行 " + chosen.taskPending()
                    + " 项，工作量点数 " + chosen.workloadPoints() + "）。"
                    + String.join("；", chosen.reasons());
    Map<String, String> payload = new LinkedHashMap<>();
    payload.put("form", "nurse-assign");
    payload.put("nurseId", chosen.nurseId());
    payload.put("nurseName", chosen.nurseName() == null ? "" : chosen.nurseName());
    payload.put("taskId", task == null ? "" : task.taskId());
    payload.put("comment", comment);
    return new AssistantChatService.ToolResult(head
            + (confirmToken != null
                    ? "任务「" + task.title() + "」可在下方直接确认指派，或跳转护理页查看全部任务。"
                    : taskQueryFailed
                            ? "点下方按钮跳转护理页，排班会自动填入，确认后生效。"
                            : "当前没有未分派的待派任务，点下方按钮跳转护理页查看任务列表。"),
            new AssistantChatService.Action("prefill", "/nursing",
                    designated ? "跳转并填入指定排班" : "跳转并填入推荐排班",
                    payload, confirmToken, confirmSummary), null);
}

/**
 * 本病区护士列表：工作量候选（今日已有任务的护士，含待执行数）与护士目录中
 * 本病区科室的住院护士（INPATIENT/BOTH、启用、数字编号）合并去重，
 * 保证指定一位今日尚无任务的空闲护士也能校验通过。
 */
private List<NurseAssignmentRecommendService.Candidate> wardNurseCandidates(
        String wardId, List<NurseAssignmentRecommendService.Candidate> candidates) {
    Map<String, NurseAssignmentRecommendService.Candidate> byId = new LinkedHashMap<>();
    if (candidates != null) {
        candidates.forEach(c -> byId.put(c.nurseId(), c));
    }
    if (staffPort != null && wardId != null) {
        try {
            var ward = wardMapper.selectById(Long.valueOf(wardId));
            String departmentId = ward == null || ward.getDepartmentId() == null
                    ? null : Long.toString(ward.getDepartmentId());
            var page = staffPort.listNurses(new com.carelink.inpatient.infrastructure
                    .integration.port.StaffPort.NurseSearchQuery(
                    departmentId, "INPATIENT", "ACTIVE", 1, 100));
            if (page != null && page.items() != null) {
                for (var nurse : page.items()) {
                    if (nurse.nurseId() == null || !nurse.nurseId().chars().allMatch(Character::isDigit)
                            || nurse.nurseName() == null || nurse.nurseName().isBlank()) {
                        continue;
                    }
                    byId.putIfAbsent(nurse.nurseId(),
                            new NurseAssignmentRecommendService.Candidate(
                                    nurse.nurseId(), nurse.nurseName(), 0, 0, 0.0, 0.0,
                                    List.of("本病区护士，今日暂无已分派任务")));
                }
            }
        } catch (RuntimeException ignored) {
            // 目录不可用时退回工作量候选名单校验，不阻断推荐派工
        }
    }
    return List.copyOf(byId.values());
}

private static String nurseOptionsText(List<NurseAssignmentRecommendService.Candidate> nurses) {
    List<String> parts = new ArrayList<>();
    for (var nurse : nurses) {
        parts.add((nurse.nurseName() == null ? "护士" : nurse.nurseName())
                + "（待执行 " + nurse.taskPending() + " 项）");
    }
    return String.join("、", parts);
}

private static String taskOptionsText(
        List<com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask> tasks) {
    List<String> parts = new ArrayList<>();
    for (var task : tasks.stream().limit(10).toList()) {
        parts.add("「" + task.title() + "」"
                + (task.plannedAt() == null ? "" : "（" + task.plannedAt().toLocalDate() + "）")
                + "编号 " + task.taskId());
    }
    return String.join("、", parts) + (tasks.size() > 10 ? "等共 " + tasks.size() + " 项" : "");
}

/**
 * 从原话解析指定护士：先命中本病区护士姓名（最长优先），
 * 否则解析“派给/指派给/交给/让…护士”式指定（不在名单中也会返回，
 * 由上层拒绝并列出可选）；“派给谁/哪位合适”等询问不算指定。
 */
private static String specifiedNurseFromMessage(
        String message, List<NurseAssignmentRecommendService.Candidate> wardNurses) {
    if (message == null || message.isBlank()) {
        return null;
    }
    String best = null;
    for (var nurse : wardNurses) {
        String name = nurse.nurseName();
        // 姓名须出现在指定语境（派给/交给/让/由…姓名，或姓名负责/去执行），
        // 避免“护士长派工派给谁”把说话人自己误判为指定护士
        boolean designatedContext = name != null && name.length() >= 2
                && (java.util.regex.Pattern.compile(
                        "(?:派给|指派给|分配给|分给|交给|指定护士|指定|让|由)"
                                + java.util.regex.Pattern.quote(name)).matcher(message).find()
                || java.util.regex.Pattern.compile(
                        java.util.regex.Pattern.quote(name) + "(?:负责|去|来做|执行|处理)")
                        .matcher(message).find());
        if (designatedContext && (best == null || name.length() > best.length())) {
            best = name;
        }
    }
    if (best != null) {
        return best;
    }
    java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
            "(?:派给|指派给|分配给|分给|交给|指定护士|指定|让)([\\u4e00-\\u9fff]{2,4}?)"
                    + "(?=去|来|做|负责|执行|处理|跟进|，|。|、|；|\\s|$)")
            .matcher(message);
    if (matcher.find()) {
        String candidate = matcher.group(1).trim();
        if (!Set.of("谁", "哪位", "哪个", "哪名", "合适", "推荐", "护士", "一位", "一个")
                .contains(candidate)
                && !candidate.startsWith("谁") && !candidate.contains("合适")) {
            return candidate;
        }
    }
    return null;
}

private static final List<String> TASK_KEYWORDS = List.of(
        "输液", "雾化", "换药", "测血压", "血压", "巡视", "发药", "口服", "注射", "采血",
        "血糖", "体温", "翻身", "吸痰", "监护", "宣教", "核对", "监测", "晨间护理",
        "口腔护理", "导尿", "灌肠", "心电图", "评估", "入院宣教", "出院宣教");

/**
 * 指定任务文本：模型参数优先；参数为空/泛称（“新任务/派工任务”）时
 * 从原话取任务关键词。泛称视为未指定具体任务。
 */
private static String specifiedTaskText(String taskDescription, String message) {
    String text = taskDescription == null ? "" : taskDescription.trim();
    if (!text.isBlank() && !isGenericTaskText(text)) {
        return text;
    }
    if (message != null) {
        for (String keyword : TASK_KEYWORDS) {
            if (message.contains(keyword)) {
                return keyword;
            }
        }
    }
    return null;
}

private static boolean isGenericTaskText(String text) {
    String stripped = text.replaceAll("[\\s，。；、：:]", "")
            .replace("派工", "").replace("护理", "").replace("新来一个", "")
            .replace("新", "").replace("任务", "").replace("待派", "")
            .replace("待分派", "").replace("未分派", "");
    return stripped.isBlank();
}

/** 按指定文本匹配未分派任务：标题精确/包含 > 描述包含 > 关键词命中，同分按计划时间先后。 */
private static List<com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask> matchTasks(
        List<com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask> tasks,
        String specifiedText) {
    String needle = specifiedText.replaceAll("[\\s，。；、：:]", "");
    record Scored(com.carelink.inpatient.application.nursing.NursingModels.ExecutionTask task, int score) {
    }
    List<Scored> scored = new ArrayList<>();
    for (var task : tasks) {
        String title = task.title() == null ? "" : task.title().replaceAll("[\\s，。；、：:]", "");
        String description = task.description() == null ? ""
                : task.description().replaceAll("[\\s，。；、：:]", "");
        int score = 0;
        if (!title.isBlank() && title.equals(needle)) {
            score = 100;
        } else if (!title.isBlank() && (title.contains(needle) || needle.contains(title))) {
            score = 80;
        } else if (!description.isBlank() && description.contains(needle)) {
            score = 60;
        } else {
            for (String keyword : TASK_KEYWORDS) {
                if (needle.contains(keyword) && (title.contains(keyword)
                        || description.contains(keyword))) {
                    score = Math.max(score, 40);
                }
            }
        }
        if (score > 0) {
            scored.add(new Scored(task, score));
        }
    }
    if (scored.isEmpty()) {
        return List.of();
    }
    int best = scored.stream().mapToInt(Scored::score).max().orElse(0);
    return scored.stream().filter(s -> s.score() == best).map(Scored::task).toList();
}
}
