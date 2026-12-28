package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.emr.EmrCommandService;
import com.carelink.inpatient.application.emr.EmrModels.DraftSaveRequest;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecord;
import com.carelink.inpatient.application.emr.EmrModels.EmrRecordCreateRequest;
import com.carelink.inpatient.application.emr.EmrModels.SectionInput;
import com.carelink.inpatient.application.emr.EmrQueryService;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 个人 AI 助手病历草稿准备与医生确认后写入 DRAFT（绝不直接落库或自动签名）。 */
public final class AssistantEmrDraftSupport {

    private static final Logger log = LoggerFactory.getLogger(AssistantEmrDraftSupport.class);
    private static final Set<RoleCode> DOCTOR_ROLES = Set.of(RoleCode.RESIDENT, RoleCode.ATTENDING, RoleCode.CHIEF);
    private static final Set<String> SUPPORTED_RECORD_TYPES = Set.of("DAILY_COURSE", "FIRST_COURSE", "ADMISSION");

    private AssistantEmrDraftSupport() {
    }

    public static AssistantChatService.ToolResult prepareDraft(
            AuthenticatedActor actor,
            String message,
            String encounterId,
            String patientName,
            String requestedRecordType,
            String rawContent,
            AssistantConfirmStore confirmStore,
            EmrQueryService emrQueries) {
        String safeMessage = message == null ? "" : message.trim();
        String targetEncounter = encounterId == null ? "" : encounterId.trim();
        String patientLabel = patientName == null ? "" : patientName.trim();
        // 临床安全：病历草稿只能写进会话已选患者。无已选患者时即使模型/原话提到了
        // 某位患者也不自动解析落笔，必须先由医生在顶部明确选择患者。
        if (targetEncounter.isBlank()) {
            return AssistantChatService.ToolResult.clarification(
                    "请先在 AI 助手顶部选择患者后再整理病历草稿"
                            + (patientLabel.isBlank() ? "。" : "（你提到的是「" + patientLabel
                                    + "」，请先选中该患者再重试）。"));
        }
        List<com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox> boxes = accessiblePatients(emrQueries);
        var patientBox = boxes.stream()
                .filter(box -> targetEncounter.equals(box.encounterId()))
                .findFirst().orElse(null);
        if (patientBox == null) {
            return new AssistantChatService.ToolResult(
                    "无法读取该患者数据，请确认已选择当前有权限的患者后再整理病历草稿。", null, null);
        }
        // 模型传参的患者姓名/编号/住院号必须与已选患者一致；不一致绝不把草稿
        // 写进已选患者的病历，拒绝并要求重新选患者。
        if (!patientLabel.isBlank() && !matchesPatient(patientBox, patientLabel)) {
            return AssistantChatService.ToolResult.clarification(
                    "草稿目标患者与已选患者不一致：已选患者为「" + displayName(patientBox)
                            + "」（住院号 " + displayInpatientNo(patientBox) + "），你指定的是「"
                            + patientLabel + "」。未生成草稿，请在 AI 助手顶部重新选择患者后再重试。");
        }
        // 医生原话中出现其他患者的姓名/编号/住院号同样视为目标不一致（防串患者），
        // 即使模型没有把患者填进参数也不能落笔到已选患者。
        var mentionedOther = mentionedOtherPatient(boxes, patientBox,
                safeMessage + "\n" + (rawContent == null ? "" : rawContent));
        if (mentionedOther != null) {
            return AssistantChatService.ToolResult.clarification(
                    "草稿目标患者与已选患者不一致：已选患者为「" + displayName(patientBox)
                            + "」（住院号 " + displayInpatientNo(patientBox) + "），原话提到的是「"
                            + displayName(mentionedOther) + "」（住院号 "
                            + displayInpatientNo(mentionedOther)
                            + "）。未生成草稿，请在 AI 助手顶部重新选择患者后再重试。");
        }
        patientLabel = displayName(patientBox);
        String recordType = resolveRecordType(requestedRecordType, safeMessage);
        String draftContent = resolveDraftContent(rawContent, safeMessage);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        String title = AssistantClinicalFormatter.recordTypeLabel(recordType) + "（" + today + "）";
        // 摘要不携带患者姓名/住院号等 PII，避免进入 ai_tool_call 的 CONFIRM_TOKEN JSON
        String summary = "创建病历草稿：" + title;
        Map<String, String> params = new LinkedHashMap<>();
        params.put("encounterId", targetEncounter);
        params.put("recordType", recordType);
        params.put("title", title);
        params.put("draftContent", draftContent);
        params.put("summary", summary);
        String confirmToken = confirmStore.issue(actor, "emr-draft", params);
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("form", "emr-draft");
        payload.put("encounterId", targetEncounter);
        payload.put("recordType", recordType);
        payload.put("title", title);
        payload.put("draftContent", draftContent);
        String reply = "已为已选患者「" + patientLabel + "」（住院号 " + displayInpatientNo(patientBox)
                + "）整理病历草稿：\n【" + title + "】\n" + draftContent
                + "\n\n" + summary + "。不会直接写入或自动签名，请核对患者与草稿内容/编辑下方草稿后点击『确认写入病历草稿』。";
        return new AssistantChatService.ToolResult(
                reply,
                new AssistantChatService.Action("prefill", "/emr", "前往电子病历页", payload, confirmToken, summary),
                null);
    }

    public static AssistantChatService.ConfirmResult commitDraft(
            AuthenticatedActor actor,
            String token,
            Map<String, String> params,
            String editedContent,
            JdbcTemplate jdbc,
            EmrCommandService emrCommands) {
        boolean doctorRole = DOCTOR_ROLES.stream().anyMatch(actor::hasRole);
        if (!doctorRole || actor.isOutpatientWorkstation()) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅住院医生角色可在住院工作站写入病历草稿。");
        }
        Map<String, String> safeParams = params == null ? Map.of() : params;
        String finalContent = editedContent != null && !editedContent.trim().isBlank()
                ? editedContent.trim() : safeParams.getOrDefault("draftContent", "").trim();
        if (finalContent.isBlank()) {
            throw new DomainExceptions.ValidationException("病历草稿内容不能为空");
        }
        if (finalContent.length() > 4_000) {
            throw new DomainExceptions.ValidationException("病历草稿内容过长，请精简至 4000 字以内");
        }
        String encounterId = safeParams.getOrDefault("encounterId", "").trim();
        if (encounterId.isBlank()) {
            throw new DomainExceptions.ValidationException("缺少住院记录编号，无法写入病历草稿");
        }
        String requestedType = safeParams.getOrDefault("recordType", "DAILY_COURSE").trim().toUpperCase(Locale.ROOT);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        String title = safeParams.getOrDefault("title", "").trim();
        if (title.isBlank()) {
            title = AssistantClinicalFormatter.recordTypeLabel(requestedType) + "（" + today + "）";
        }
        TemplateChoice template = resolveTemplate(jdbc, requestedType);
        int nextSeq = nextRecordSeq(jdbc, encounterId, template.recordType(), today);
        String attemptId = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        EmrRecord created = emrCommands.createInpatient(
                encounterId,
                "assistant-emr-create-" + attemptId,
                new EmrRecordCreateRequest(
                        template.templateId(),
                        template.recordType(),
                        title,
                        today,
                        nextSeq,
                        "AI_ASSISTED"));
        try {
            emrCommands.saveDraft(
                    created.recordId(),
                    "assistant-emr-save-" + attemptId,
                    new DraftSaveRequest(
                            1,
                            List.of(new SectionInput("chiefComplaint", title, finalContent, null)),
                            "AI 助手草稿写入（医生确认）"));
        } catch (RuntimeException saveEx) {
            compensateEmptyDraft(jdbc, created.recordId());
            throw saveEx;
        }
        String navigateTo = "/emr?encounterId=" + encounterId + "&recordId=" + created.recordId();
        return new AssistantChatService.ConfirmResult(
                true,
                "已为患者创建病历草稿「" + title + "」（状态：草稿，未自动签名）。可点击下方按钮打开并继续编辑。",
                navigateTo,
                "打开刚创建的病历草稿");
    }

    private static void compensateEmptyDraft(JdbcTemplate jdbc, String recordId) {
        try {
            Long id = Long.valueOf(recordId);
            jdbc.update("DELETE FROM emr_record_version WHERE record_id = ?", id);
            jdbc.update("DELETE FROM emr_record WHERE id = ? AND status = 'DRAFT' AND creation_source = 'AI_ASSISTED'", id);
        } catch (RuntimeException ex) {
            log.warn("assistant emr draft compensation failed recordId={} error={}",
                    recordId, ex.getClass().getSimpleName());
        }
    }

    private static List<com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox> accessiblePatients(
            EmrQueryService emrQueries) {
        if (emrQueries == null) {
            return List.of();
        }
        try {
            var boxes = emrQueries.myPatients();
            return boxes == null ? List.of() : boxes;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    /**
     * 指定标识是否指向该患者：姓名/患者编号/住院号必须精确相等。
     * 子串不算（如已选张三丰、指定「张三」是另一位患者），防草稿串写到同前缀患者病历。
     */
    private static boolean matchesPatient(
            com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox box, String label) {
        if (label == null || label.isBlank()) {
            return false;
        }
        String target = label.trim();
        return target.equals(box.patientName()) || target.equals(box.patientId())
                || target.equals(box.inpatientNo());
    }

    /**
     * 原话中是否提到了已选患者之外的另一位可访问患者（姓名/编号/住院号精确标识命中）。
     * 他人标识被已选患者更长标识完整覆盖时只是子串（如已选张三丰、原话「张三丰」
     * 中的「张三」），不算提到他人；未被覆盖的他人精确标识一律视为不一致——
     * 已选张三、原话「张三丰」，同名同时命中已选与他人，或同时提到两人，都拦截，
     * 防草稿串写到同前缀/同名患者病历。返回命中的他人（无则 null，取标识最长者展示）。
     */
    private static com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox mentionedOtherPatient(
            List<com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox> boxes,
            com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox selected,
            String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        List<int[]> selectedSpans = new java.util.ArrayList<>();
        for (String token : new String[]{selected.patientName(), selected.patientId(),
                selected.inpatientNo()}) {
            if (token == null || token.length() < 2) continue;
            for (int from = message.indexOf(token); from >= 0; from = message.indexOf(token, from + 1)) {
                selectedSpans.add(new int[]{from, from + token.length()});
            }
        }
        com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox other = null;
        int bestLength = 0;
        for (var box : boxes) {
            if (box.encounterId() == null || box.encounterId().equals(selected.encounterId())) {
                continue;
            }
            for (String token : new String[]{box.patientName(), box.patientId(), box.inpatientNo()}) {
                if (token == null || token.length() < 2 || token.length() <= bestLength) {
                    continue;
                }
                for (int from = message.indexOf(token); from >= 0; from = message.indexOf(token, from + 1)) {
                    final int start = from;
                    int to = from + token.length();
                    boolean coveredBySelected = selectedSpans.stream()
                            .anyMatch(span -> span[0] <= start && to <= span[1]
                                    && span[1] - span[0] > token.length());
                    if (!coveredBySelected) {
                        other = box;
                        bestLength = token.length();
                        break;
                    }
                }
            }
        }
        return other;
    }

    private static String displayName(
            com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox box) {
        return box.patientName() == null || box.patientName().isBlank() ? "已选患者" : box.patientName();
    }

    private static String displayInpatientNo(
            com.carelink.inpatient.application.emr.EmrModels.EmrPatientBox box) {
        return box.inpatientNo() == null || box.inpatientNo().isBlank() ? "未记录" : box.inpatientNo();
    }

    private static String resolveRecordType(String requestedRecordType, String message) {
        String requested = requestedRecordType == null ? "" : requestedRecordType.trim().toUpperCase(Locale.ROOT);
        if (SUPPORTED_RECORD_TYPES.contains(requested)) {
            return requested;
        }
        if (message.contains("首次病程")) {
            return "FIRST_COURSE";
        }
        if (message.contains("入院记录")) {
            return "ADMISSION";
        }
        return "DAILY_COURSE";
    }

    private static String resolveDraftContent(String rawContent, String message) {
        if (rawContent != null && !rawContent.trim().isBlank()) {
            return rawContent.trim();
        }
        String cleaned = message == null ? "" : message.trim();
        cleaned = cleaned
                .replaceAll("我?想把(这个|它)?写进病历(里面)?", "")
                .replaceAll("帮我|我想|请帮我|麻烦", "")
                .replaceAll("把(这个|它)?写进病历(里面)?|写进病历(里面)?|写入病历(里面)?|记入病历(里面)?", "")
                .replaceAll("写一份病历|写份病历|写病程|记病程|新建病历|病历草稿", "")
                .replaceAll("我最近|最近", "")
                .replace("问了他的", "询问患者")
                .replace("问了她的", "询问患者")
                .replace("问了患者", "询问患者")
                .replace("他说", "患者自诉")
                .replace("她说", "患者自诉")
                .trim();
        cleaned = cleaned.replaceAll("^[，。；、：:\\s]+|[，。；、：:\\s]+$", "");
        if (cleaned.isBlank()) {
            cleaned = message == null ? "" : message.trim();
        }
        if (!cleaned.endsWith("。") && !cleaned.endsWith("！") && !cleaned.endsWith("？")) {
            cleaned = cleaned + "。";
        }
        return cleaned.length() > 1000 ? cleaned.substring(0, 1000) : cleaned;
    }

    private static TemplateChoice resolveTemplate(JdbcTemplate jdbc, String requestedType) {
        try {
            var rows = jdbc.queryForList(
                    "SELECT id, record_type FROM emr_template WHERE status = 'ACTIVE' AND record_type = ? "
                            + "ORDER BY id DESC LIMIT 1",
                    requestedType);
            TemplateChoice choice = firstTemplate(rows);
            if (choice != null) {
                return choice;
            }
            rows = jdbc.queryForList(
                    "SELECT id, record_type FROM emr_template WHERE status = 'ACTIVE' "
                            + "AND record_type IN ('DAILY_COURSE','FIRST_COURSE','ADMISSION','DISCHARGE') "
                            + "ORDER BY id DESC LIMIT 1");
            choice = firstTemplate(rows);
            if (choice != null) {
                return choice;
            }
        } catch (RuntimeException ex) {
            throw new DomainExceptions.StateConflictException("未找到可用的病历模板，请稍后重试或联系管理员配置模板。");
        }
        throw new DomainExceptions.ResourceNotFoundException("未找到可用的病历模板，请联系管理员配置后再试。");
    }

    private static TemplateChoice firstTemplate(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        Map<String, Object> raw = rows.get(0);
        Map<String, Object> row = new LinkedHashMap<>();
        raw.forEach((key, value) -> row.put(String.valueOf(key).toLowerCase(Locale.ROOT), value));
        Object id = row.get("id");
        Object recordType = row.get("record_type");
        if (id == null || recordType == null) {
            return null;
        }
        return new TemplateChoice(String.valueOf(id), String.valueOf(recordType));
    }

    private static int nextRecordSeq(JdbcTemplate jdbc, String encounterId, String recordType, LocalDate today) {
        try {
            Object max = jdbc.queryForObject(
                    "SELECT COALESCE(MAX(record_seq), 0) FROM emr_record "
                            + "WHERE encounter_id = ? AND record_type = ? AND record_date = ?",
                    Object.class,
                    Long.valueOf(encounterId),
                    recordType,
                    Date.valueOf(today));
            int current = max instanceof Number number ? number.intValue()
                    : max == null || String.valueOf(max).isBlank() ? 0 : Integer.parseInt(String.valueOf(max));
            return current + 1;
        } catch (RuntimeException ex) {
            throw new DomainExceptions.StateConflictException("无法生成病历序号，请稍后重试。");
        }
    }

    private record TemplateChoice(String templateId, String recordType) {
    }
}
