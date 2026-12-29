package com.carelink.inpatient.infrastructure.integration.joint;

import com.carelink.inpatient.application.port.AiPort.AiChatRequest;
import com.carelink.inpatient.application.port.AiPort.AiMessage;
import com.carelink.inpatient.application.port.AiPort.InpatientAiScene;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 沈组到余组 AI-001 / AI-002 出站载荷适配器。
 *
 * <p>只在单次方法调用内处理深拷贝、脱敏、可逆短别名映射与场景字段补齐，
 * 不修改调用方节点、不落库、不打日志；脱敏与长度收敛口径对齐余组
 * {@code AiService.SENSITIVE} / {@code validate()}。
 */
final class JointAiPayloadAdapter {

    static final String PLACEHOLDER = "[已脱敏]";
    private static final int STRUCTURED_MAX_CHARS = 48000;
    private static final int STRUCTURED_TARGET_CHARS = 47000;
    private static final int CHAT_MAX_CHARS = 42000;
    private static final int CHAT_TARGET_CHARS = 41500;

    private static final Set<String> FORBIDDEN_KEYS = Set.of(
            "password", "token", "realname", "patientname", "doctorname", "employeeno",
            "idcard", "phone", "address", "apikey", "patientid", "userid");

    private static final String FORBIDDEN_KEY_ALTERNATION =
            "password|token|realName|patientName|doctorName|employeeNo|idCard|phone|address|apiKey|patientId|userId";

    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)\"(?:password|token|realName|patientName|doctorName|employeeNo|idCard|phone|address|apiKey|patientId|userId)\"\\s*:|"
                    + "1[3-9]\\d{9}|\\d{17}[\\dX]|[\\w.-]+@[\\w.-]+|(?:姓名|身份证|住址|手机号)[:：]|sk-[a-z0-9]{12,}");

    private static final Pattern FORBIDDEN_KEY_WORD = Pattern.compile("(?i)(?:" + FORBIDDEN_KEY_ALTERNATION + ")");
    private static final Pattern LABELED_VALUE = Pattern.compile(
            "(?:姓名|身份证号?|住址|手机号)\\s*[:：]\\s*[^\\s,，;；。\\]\\}]*");
    private static final Pattern SK_KEY = Pattern.compile("(?i)sk-[a-z0-9]{12,}");
    private static final Pattern EMAIL = Pattern.compile("[\\w.-]+@[\\w.-]+");
    private static final Pattern LONG_NUMBERS = Pattern.compile("\\d{11,}[Xx]?");
    private static final Pattern LONG_ID_RUN = Pattern.compile("\\d{11,}");
    private static final Pattern ALIAS_TOKEN = Pattern.compile("REF_\\d+");

    private static final List<String> DEFAULT_INTENT_ACTIONS = List.of(
            "APPLY_PATHWAY", "CREATE_ORDER_DRAFT", "GENERATE_EMR", "PREPARE_DISCHARGE", "QUERY");

    private static final Set<String> PROTECTED_SCALARS = Set.of("recordType", "allergyStatus", "shiftCode");

    private final ObjectMapper objectMapper;

    JointAiPayloadAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    record PreparedStructured(JsonNode input, Map<String, String> aliases) {
    }

    PreparedStructured prepareStructured(InpatientAiScene scene, JsonNode input) {
        ObjectNode copied;
        if (input != null && input.isObject()) {
            copied = (ObjectNode) input.deepCopy();
        } else {
            copied = objectMapper.createObjectNode();
        }
        AliasState aliases = new AliasState();
        JsonNode cleaned = sanitizeNode(copied, false, aliases);
        ObjectNode out = cleaned != null && cleaned.isObject()
                ? (ObjectNode) cleaned
                : objectMapper.createObjectNode();
        adaptStructuredInput(scene, out);
        trimStructured(scene, out);
        ensureNoSensitive(out);
        return new PreparedStructured(out, Map.copyOf(aliases.aliasToOriginal));
    }

    JsonNode adaptStructuredOutput(InpatientAiScene scene, JsonNode output, Map<String, String> aliases) {
        if (output == null) {
            return null;
        }
        JsonNode restored = restoreAliases(output, aliases == null ? Map.of() : aliases);
        if (!(restored instanceof ObjectNode object)) {
            return restored;
        }
        if (scene == InpatientAiScene.EMR_GENERATION) {
            JsonNode draft = object.get("draft");
            if (draft != null && draft.isTextual() && !draft.textValue().isBlank()) {
                JsonNode draftText = object.get("draftText");
                if (draftText == null || draftText.isNull()
                        || (draftText.isTextual() && draftText.textValue().isBlank())) {
                    object.set("draftText", TextNode.valueOf(draft.textValue()));
                }
            }
        } else if (scene == InpatientAiScene.INPATIENT_DOCTOR_RANK) {
            JsonNode ranked = object.get("ranked");
            if (ranked != null && ranked.isArray()) {
                for (JsonNode row : ranked) {
                    if (!(row instanceof ObjectNode rowObject)) {
                        continue;
                    }
                    String doctorId = textOf(rowObject.get("doctorId"));
                    if (doctorId == null || doctorId.isBlank()) {
                        String candidateId = textOf(rowObject.get("candidateId"));
                        if (candidateId != null && !candidateId.isBlank()) {
                            rowObject.put("doctorId", candidateId);
                        }
                    }
                }
            }
        } else if (scene == InpatientAiScene.ORDER_REVIEW) {
            String explanation = textOf(object.get("explanation"));
            if (explanation == null || explanation.isBlank()) {
                JsonNode warnings = object.get("warnings");
                if (warnings != null && warnings.isArray() && !warnings.isEmpty()) {
                    List<String> parts = new ArrayList<>();
                    for (JsonNode warning : warnings) {
                        if (warning == null || warning.isNull()) {
                            continue;
                        }
                        String text = warning.isTextual() ? warning.textValue() : warning.asText("");
                        if (text != null && !text.isBlank()) {
                            parts.add(text.trim());
                        }
                    }
                    if (!parts.isEmpty()) {
                        object.put("explanation", String.join("；", parts));
                    }
                }
            }
        }
        return object;
    }

    AiChatRequest prepareChat(AiChatRequest request, String requestId) {
        if (request == null) {
            return null;
        }
        List<AiMessage> messages = sanitizeMessages(request.messages());
        if (messages.isEmpty()) {
            messages = List.of(new AiMessage("user", "请根据现有信息整理要点。"));
        }
        if (messages.size() > 30) {
            messages = new ArrayList<>(messages.subList(messages.size() - 30, messages.size()));
        }
        String promptVersion = normalizePromptVersion(request.sceneCode(), request.promptVersion());
        while (messages.size() > 1
                && chatLength(requestId, request.sceneCode(), messages, promptVersion) > CHAT_TARGET_CHARS) {
            messages = new ArrayList<>(messages.subList(1, messages.size()));
        }
        int guard = 0;
        while (chatLength(requestId, request.sceneCode(), messages, promptVersion) > CHAT_TARGET_CHARS
                && guard++ < 32) {
            int lastIndex = messages.size() - 1;
            AiMessage last = messages.get(lastIndex);
            String content = last.content() == null ? "" : last.content();
            if (content.length() <= 1) {
                break;
            }
            int surplus = chatLength(requestId, request.sceneCode(), messages, promptVersion) - CHAT_TARGET_CHARS;
            int keep = Math.max(1, content.length() - Math.max(1, surplus + 8));
            String truncated = truncate(content, keep);
            if (truncated.isBlank()) {
                truncated = "…";
            }
            List<AiMessage> updated = new ArrayList<>(messages);
            updated.set(lastIndex, new AiMessage(last.role(), truncated));
            messages = updated;
        }
        return new AiChatRequest(requestId, request.sceneCode(), List.copyOf(messages), promptVersion);
    }

    private List<AiMessage> sanitizeMessages(List<AiMessage> rawMessages) {
        if (rawMessages == null || rawMessages.isEmpty()) {
            return List.of();
        }
        List<AiMessage> sanitized = new ArrayList<>();
        for (AiMessage raw : rawMessages) {
            if (raw == null) {
                continue;
            }
            String content = raw.content();
            if (content == null || content.isBlank()) {
                continue;
            }
            String role = "assistant".equals(raw.role()) ? "assistant" : "user";
            String safe = sanitizeText(content);
            if (safe == null || safe.isBlank()) {
                continue;
            }
            sanitized.add(new AiMessage(role, safe));
        }
        return sanitized;
    }

    private static String normalizePromptVersion(InpatientAiScene scene, String promptVersion) {
        if (scene != InpatientAiScene.EMR_CHAT) {
            return promptVersion;
        }
        if (promptVersion == null) {
            return null;
        }
        return "emr_chat-v1".equals(promptVersion) ? promptVersion : "emr_chat-v1";
    }

    private int chatLength(String requestId, InpatientAiScene scene, List<AiMessage> messages, String promptVersion) {
        AiChatRequest probe = new AiChatRequest(requestId, scene, messages, promptVersion);
        try {
            return objectMapper.writeValueAsString(probe).length();
        } catch (JsonProcessingException ex) {
            return probe.toString().length();
        }
    }

    private void adaptStructuredInput(InpatientAiScene scene, ObjectNode out) {
        if (scene == null) {
            return;
        }
        switch (scene) {
            case EMR_GENERATION -> adaptEmrGenerationInput(out);
            case DOCTOR_INTENT -> {
                String text = textOf(out.get("text"));
                if (text == null || text.isBlank()) {
                    String utterance = textOf(out.get("utterance"));
                    out.put("text", utterance == null ? "" : utterance);
                }
                JsonNode actions = out.get("allowedActions");
                if (actions == null || actions.isNull() || !actions.isArray() || actions.isEmpty()) {
                    ArrayNode defaults = out.putArray("allowedActions");
                    DEFAULT_INTENT_ACTIONS.forEach(defaults::add);
                }
            }
            case INPATIENT_DOCTOR_RANK -> {
                JsonNode candidates = out.get("candidates");
                if (candidates == null || candidates.isNull() || !candidates.isArray()) {
                    out.putArray("candidates");
                }
                if (!out.hasNonNull("constraints")) {
                    JsonNode patient = out.get("patient");
                    ObjectNode constraints = patient != null && patient.isObject()
                            ? ((ObjectNode) patient).deepCopy()
                            : objectMapper.createObjectNode();
                    out.set("constraints", constraints);
                }
                for (JsonNode candidate : out.get("candidates")) {
                    if (!(candidate instanceof ObjectNode candidateObject)) {
                        continue;
                    }
                    String candidateId = textOf(candidateObject.get("candidateId"));
                    if (candidateId == null || candidateId.isBlank()) {
                        String doctorId = textOf(candidateObject.get("doctorId"));
                        if (doctorId != null && !doctorId.isBlank()) {
                            candidateObject.put("candidateId", doctorId);
                        }
                    }
                }
            }
            case PATHWAY_RECOMMEND -> {
                JsonNode candidates = out.get("candidates");
                if (candidates == null || candidates.isNull() || !candidates.isArray()) {
                    out.putArray("candidates");
                }
                JsonNode context = out.get("context");
                if (context == null || context.isNull() || !context.isObject()) {
                    ObjectNode built = objectMapper.createObjectNode();
                    JsonNode patient = out.get("patient");
                    if (patient != null && patient.isObject()) {
                        built.set("patient", patient.deepCopy());
                    }
                    JsonNode recommendationType = out.get("recommendationType");
                    if (recommendationType != null && !recommendationType.isNull()) {
                        built.set("recommendationType", recommendationType.deepCopy());
                    }
                    out.set("context", built);
                }
            }
            case ORDER_REVIEW -> {
                JsonNode items = out.get("items");
                if (items == null || items.isNull() || !items.isArray()) {
                    out.putArray("items");
                }
                String allergyStatus = textOf(out.get("allergyStatus"));
                if (allergyStatus == null || allergyStatus.isBlank()) {
                    out.put("allergyStatus", "UNKNOWN");
                }
                if (!out.hasNonNull("evidenceRefs") || !out.get("evidenceRefs").isArray()) {
                    out.set("evidenceRefs", extractEvidenceRefs(out));
                }
            }
            case HANDOVER_SUMMARY -> {
                JsonNode shiftCode = out.get("shiftCode");
                if (shiftCode == null || shiftCode.isNull() || !shiftCode.isTextual()) {
                    out.put("shiftCode", "");
                }
                JsonNode handoverItems = out.get("handoverItems");
                if (handoverItems == null || handoverItems.isNull() || !handoverItems.isArray()) {
                    out.putArray("handoverItems");
                }
            }
            default -> {
            }
        }
    }

    private void adaptEmrGenerationInput(ObjectNode out) {
        String recordType = textOf(out.get("recordType"));
        if (recordType == null || recordType.isBlank()) {
            boolean hasSources = out.has("sources") && !out.get("sources").isNull();
            out.put("recordType", hasSources ? "PAST_HISTORY" : "CLINICAL_RECORD");
        }
        ArrayNode sections = objectMapper.createArrayNode();
        JsonNode existingSections = out.get("sections");
        if (existingSections != null && existingSections.isArray()) {
            for (JsonNode section : existingSections) {
                if (section == null || section.isNull()) {
                    continue;
                }
                if (section.isObject() && !section.isEmpty()) {
                    sections.add(section);
                } else if (section.isTextual() && !section.textValue().isBlank()) {
                    sections.add(section.textValue());
                }
            }
        }
        if (sections.isEmpty()) {
            sections.add("GENERAL");
        }
        out.set("sections", sections);
        out.remove("allowedTools");
        JsonNode evidenceRefs = out.get("evidenceRefs");
        if (evidenceRefs == null || evidenceRefs.isNull() || !evidenceRefs.isArray() || evidenceRefs.isEmpty()) {
            out.set("evidenceRefs", extractEvidenceRefs(out));
        }
    }

    private ArrayNode extractEvidenceRefs(ObjectNode input) {
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        collectRefs(input.get("guidelineHits"), List.of("docCode", "title"), refs);
        collectRefs(input.get("history"), List.of("ref", "kind"), refs);
        collectRefs(input.get("exams"), List.of("orderNo", "sourceLabel", "itemName"), refs);
        collectRefs(input.get("labs"), List.of("sourceLabel", "itemName"), refs);
        collectRefs(input.get("inpatientOrders"), List.of("orderNo", "itemName"), refs);
        collectRefs(input.get("prescriptions"), List.of("prescriptionNo", "summary"), refs);
        collectRefs(input.get("sources"), List.of("recordId", "title", "recordType"), refs);
        ArrayNode array = objectMapper.createArrayNode();
        int count = 0;
        for (String ref : refs) {
            if (ref == null || ref.isBlank()) {
                continue;
            }
            String safe = sanitizeText(ref.trim());
            if (safe == null || safe.isBlank() || SENSITIVE.matcher(safe).find()) {
                continue;
            }
            array.add(trimRef(safe));
            if (++count >= 50) {
                break;
            }
        }
        return array;
    }

    private void collectRefs(JsonNode node, List<String> fields, Set<String> refs) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode row : node) {
                collectRefFromRow(row, fields, refs);
            }
        } else {
            collectRefFromRow(node, fields, refs);
        }
    }

    private void collectRefFromRow(JsonNode row, List<String> fields, Set<String> refs) {
        if (row == null || row.isNull()) {
            return;
        }
        if (row.isObject()) {
            for (String field : fields) {
                String value = textOf(row.get(field));
                if (value != null && !value.isBlank()) {
                    refs.add(value.trim());
                    return;
                }
            }
        } else if (row.isTextual() && !row.textValue().isBlank()) {
            refs.add(row.textValue().trim());
        }
    }

    private static String trimRef(String value) {
        return value.length() <= 200 ? value : truncate(value, 200);
    }

    private JsonNode sanitizeNode(JsonNode node, boolean identifierContext, AliasState aliases) {
        if (node == null || node.isNull()) {
            return node == null ? null : node.deepCopy();
        }
        if (node.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                if (isForbiddenKey(key)) {
                    continue;
                }
                String safeKey = sanitizeText(key);
                if (safeKey == null || safeKey.isEmpty()) {
                    safeKey = PLACEHOLDER;
                }
                String uniqueKey = safeKey;
                int suffix = 2;
                while (out.has(uniqueKey)) {
                    uniqueKey = safeKey + "_" + suffix++;
                }
                boolean childIdentifier = identifierContext || isIdentifierField(key);
                JsonNode cleaned = sanitizeNode(entry.getValue(), childIdentifier, aliases);
                if (cleaned != null) {
                    out.set(uniqueKey, cleaned);
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = objectMapper.createArrayNode();
            for (JsonNode child : node) {
                JsonNode cleaned = sanitizeNode(child, identifierContext, aliases);
                if (cleaned != null) {
                    out.add(cleaned);
                }
            }
            return out;
        }
        if (node.isTextual()) {
            String value = node.textValue();
            if (identifierContext && isLongIdentifier(value)) {
                return TextNode.valueOf(aliases.aliasFor(value));
            }
            return TextNode.valueOf(sanitizeText(value));
        }
        if (node.isNumber()) {
            String raw = node.asText();
            if (identifierContext && isLongIdentifier(raw)) {
                return TextNode.valueOf(aliases.aliasFor(raw));
            }
            if (LONG_NUMBERS.matcher(raw).find() || SENSITIVE.matcher(raw).find()) {
                return TextNode.valueOf(PLACEHOLDER);
            }
            return node.deepCopy();
        }
        return node.deepCopy();
    }

    private static boolean isForbiddenKey(String key) {
        return key != null && FORBIDDEN_KEYS.contains(key.trim().toLowerCase(Locale.ROOT));
    }

    private static boolean isIdentifierField(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.equals("ref") || lower.endsWith("ref") || lower.endsWith("no")) {
            return true;
        }
        String compact = lower.replace("_", "");
        return compact.endsWith("id") || compact.endsWith("ids");
    }

    private static boolean isLongIdentifier(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return LONG_ID_RUN.matcher(trimmed).find();
    }

    String sanitizeText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = sanitizeEmbeddedKeyPairs(text);
        out = LABELED_VALUE.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER));
        out = SK_KEY.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER));
        out = EMAIL.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER));
        out = LONG_NUMBERS.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER));
        if (SENSITIVE.matcher(out).find()) {
            out = SENSITIVE.matcher(out).replaceAll(Matcher.quoteReplacement(PLACEHOLDER));
        }
        return out;
    }

    /**
     * 清理自由文本中嵌入的 JSON 片段（如上下文里带入的 {"userId":"..."}）：
     * 连同紧随其后的标量值一起替换，避免只删键名仍残留值。
     */
    private static String sanitizeEmbeddedKeyPairs(String text) {
        Matcher matcher = FORBIDDEN_KEY_WORD.matcher(text);
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (matcher.find()) {
            int keyStart = matcher.start();
            int keyEnd = matcher.end();
            if (keyStart < cursor) {
                continue;
            }
            int openingQuote = keyStart - 1;
            if (openingQuote < cursor || text.charAt(openingQuote) != '"') {
                continue;
            }
            int afterKey = keyEnd;
            if (afterKey < text.length() && text.charAt(afterKey) == '\\'
                    && afterKey + 1 < text.length() && text.charAt(afterKey + 1) == '"') {
                afterKey += 2;
            } else if (afterKey < text.length() && text.charAt(afterKey) == '"') {
                afterKey++;
            } else {
                continue;
            }
            while (afterKey < text.length() && Character.isWhitespace(text.charAt(afterKey))) {
                afterKey++;
            }
            if (afterKey >= text.length() || text.charAt(afterKey) != ':') {
                continue;
            }
            int valueStart = afterKey + 1;
            while (valueStart < text.length() && Character.isWhitespace(text.charAt(valueStart))) {
                valueStart++;
            }
            int valueEnd = valueStart;
            if (valueStart < text.length()) {
                if (text.charAt(valueStart) == '\\' && valueStart + 1 < text.length()
                        && text.charAt(valueStart + 1) == '"') {
                    valueEnd = consumeEscapedQuote(text, valueStart);
                } else if (text.charAt(valueStart) == '"') {
                    valueEnd = consumeQuote(text, valueStart);
                } else {
                    int end = valueStart;
                    while (end < text.length() && ",}]\r\n".indexOf(text.charAt(end)) < 0
                            && !Character.isWhitespace(text.charAt(end))) {
                        end++;
                    }
                    valueEnd = end;
                }
            }
            int replaceStart = openingQuote;
            if (replaceStart > cursor && text.charAt(replaceStart - 1) == '\\') {
                replaceStart--;
            }
            if (valueEnd <= replaceStart) {
                continue;
            }
            out.append(text, cursor, replaceStart).append(PLACEHOLDER);
            cursor = valueEnd;
        }
        out.append(text, cursor, text.length());
        return out.toString();
    }

    private static int consumeQuote(String text, int start) {
        int i = start + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                i += 2;
                continue;
            }
            if (c == '"') {
                return i + 1;
            }
            i++;
        }
        return text.length();
    }

    private static int consumeEscapedQuote(String text, int start) {
        int i = start + 2;
        while (i + 1 < text.length()) {
            if (text.charAt(i) == '\\' && text.charAt(i + 1) == '"') {
                return i + 2;
            }
            i++;
        }
        return text.length();
    }

    private JsonNode restoreAliases(JsonNode node, Map<String, String> aliases) {
        if (node == null || node.isNull()) {
            return node == null ? null : node.deepCopy();
        }
        if (node.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                out.set(entry.getKey(), restoreAliases(entry.getValue(), aliases));
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = objectMapper.createArrayNode();
            for (JsonNode child : node) {
                out.add(restoreAliases(child, aliases));
            }
            return out;
        }
        if (node.isTextual()) {
            return TextNode.valueOf(restoreText(node.textValue(), aliases));
        }
        return node.deepCopy();
    }

    private static String restoreText(String text, Map<String, String> aliases) {
        if (text == null || aliases.isEmpty() || !text.contains("REF_")) {
            return text;
        }
        String exact = aliases.get(text);
        if (exact != null) {
            return exact;
        }
        Matcher matcher = ALIAS_TOKEN.matcher(text);
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        boolean changed = false;
        while (matcher.find()) {
            String original = aliases.get(matcher.group());
            if (original == null) {
                continue;
            }
            out.append(text, cursor, matcher.start()).append(original);
            cursor = matcher.end();
            changed = true;
        }
        if (!changed) {
            return text;
        }
        out.append(text, cursor, text.length());
        return out.toString();
    }

    private void trimStructured(InpatientAiScene scene, ObjectNode root) {
        if (serializedLength(root) <= STRUCTURED_TARGET_CHARS) {
            return;
        }
        Set<String> requiredArrays = requiredArrayKeys(scene);
        int guard = 0;
        while (serializedLength(root) > STRUCTURED_TARGET_CHARS && guard++ < 10000) {
            StringLeaf longest = findLongestStringLeaf(root, root, PROTECTED_SCALARS, null, null, null, -1);
            if (longest != null) {
                int current = serializedLength(root);
                int surplus = current - STRUCTURED_TARGET_CHARS;
                int cut = Math.max(1, Math.min(longest.value.length() - 1, surplus + 16));
                int keep = Math.max(1, longest.value.length() - cut);
                longest.replace(truncate(longest.value, keep));
                continue;
            }
            ArrayRef arrayRef = findLargestTrimmableArray(root, root, requiredArrays, null, null, null, -1);
            if (arrayRef != null) {
                int surplus = serializedLength(root) - STRUCTURED_TARGET_CHARS;
                int average = Math.max(1, arrayRef.serializedSize / Math.max(1, arrayRef.array.size()));
                int remove = Math.max(1, Math.min(arrayRef.array.size() - arrayRef.minSize,
                        (surplus + average - 1) / average));
                for (int i = 0; i < remove; i++) {
                    arrayRef.array.remove(arrayRef.array.size() - 1);
                }
                continue;
            }
            break;
        }
        if (serializedLength(root) > STRUCTURED_MAX_CHARS) {
            trimOptionalRootFields(scene, root);
        }
        while (serializedLength(root) > STRUCTURED_MAX_CHARS) {
            StringLeaf longest = findLongestStringLeaf(root, root, Set.of(), null, null, null, -1);
            if (longest == null) {
                break;
            }
            longest.replace(truncate(longest.value, Math.max(1, longest.value.length() - 1024)));
        }
    }

    private void trimOptionalRootFields(InpatientAiScene scene, ObjectNode root) {
        Set<String> required = requiredFields(scene);
        while (serializedLength(root) > STRUCTURED_TARGET_CHARS) {
            String largest = null;
            int largestSize = -1;
            var names = root.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (required.contains(name)) {
                    continue;
                }
                int size = serializedLength(root.get(name));
                if (size > largestSize) {
                    largest = name;
                    largestSize = size;
                }
            }
            if (largest == null) {
                return;
            }
            root.remove(largest);
        }
    }

    private static Set<String> requiredFields(InpatientAiScene scene) {
        if (scene == null) {
            return Set.of();
        }
        return switch (scene) {
            case EMR_GENERATION -> Set.of("recordType", "sections", "evidenceRefs");
            case DOCTOR_INTENT -> Set.of("text", "allowedActions");
            case INPATIENT_DOCTOR_RANK -> Set.of("candidates", "constraints");
            case PATHWAY_RECOMMEND -> Set.of("candidates", "context");
            case ORDER_REVIEW -> Set.of("items", "allergyStatus", "evidenceRefs");
            case HANDOVER_SUMMARY -> Set.of("handoverItems", "shiftCode");
            default -> Set.of();
        };
    }

    private static Set<String> requiredArrayKeys(InpatientAiScene scene) {
        if (scene == null) {
            return Set.of();
        }
        return switch (scene) {
            case EMR_GENERATION -> Set.of("sections", "evidenceRefs");
            case DOCTOR_INTENT -> Set.of("allowedActions");
            case INPATIENT_DOCTOR_RANK -> Set.of("candidates");
            case PATHWAY_RECOMMEND -> Set.of("candidates");
            case ORDER_REVIEW -> Set.of("items", "evidenceRefs");
            case HANDOVER_SUMMARY -> Set.of("handoverItems");
            default -> Set.of();
        };
    }

    private StringLeaf findLongestStringLeaf(JsonNode node, ObjectNode root, Set<String> protectedScalars,
                                             ObjectNode parentObject, String parentField,
                                             ArrayNode parentArray, int parentIndex) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            if (parentObject == root && protectedScalars.contains(parentField)) {
                return null;
            }
            String value = node.textValue();
            if (value == null || value.length() <= 1) {
                return null;
            }
            return new StringLeaf(parentObject, parentField, parentArray, parentIndex, value);
        }
        StringLeaf best = null;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                StringLeaf candidate = findLongestStringLeaf(entry.getValue(), root, protectedScalars,
                        object, entry.getKey(), null, -1);
                if (candidate != null && (best == null || candidate.value.length() > best.value.length())) {
                    best = candidate;
                }
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                StringLeaf candidate = findLongestStringLeaf(array.get(i), root, protectedScalars,
                        null, null, array, i);
                if (candidate != null && (best == null || candidate.value.length() > best.value.length())) {
                    best = candidate;
                }
            }
        }
        return best;
    }

    private ArrayRef findLargestTrimmableArray(JsonNode node, ObjectNode root, Set<String> requiredArrays,
                                               ObjectNode parentObject, String parentField,
                                               ArrayNode parentArray, int parentIndex) {
        if (node == null || node.isNull()) {
            return null;
        }
        ArrayRef best = null;
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            int minSize = 0;
            if (parentObject == root && requiredArrays.contains(parentField) && array.size() > 0) {
                minSize = 1;
            }
            if (array.size() > minSize) {
                best = new ArrayRef(array, minSize, serializedLength(array));
            }
            for (int i = 0; i < array.size(); i++) {
                ArrayRef candidate = findLargestTrimmableArray(array.get(i), root, requiredArrays,
                        null, null, array, i);
                if (candidate != null && (best == null || candidate.serializedSize > best.serializedSize)) {
                    best = candidate;
                }
            }
        } else if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                ArrayRef candidate = findLargestTrimmableArray(entry.getValue(), root, requiredArrays,
                        object, entry.getKey(), null, -1);
                if (candidate != null && (best == null || candidate.serializedSize > best.serializedSize)) {
                    best = candidate;
                }
            }
        }
        return best;
    }

    private void ensureNoSensitive(ObjectNode root) {
        if (!SENSITIVE.matcher(serializedJson(root)).find()) {
            return;
        }
        scrubResidual(root);
    }

    private void scrubResidual(JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> fields = new ArrayList<>();
            object.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) {
                JsonNode child = object.get(field);
                if (child == null) {
                    continue;
                }
                if (child.isTextual()) {
                    String safe = sanitizeText(child.textValue());
                    object.put(field, safe == null ? "" : safe);
                } else if (child.isNumber()) {
                    String raw = child.asText();
                    if (LONG_NUMBERS.matcher(raw).find() || SENSITIVE.matcher(raw).find()) {
                        object.put(field, PLACEHOLDER);
                    }
                } else if (child.isObject() || child.isArray()) {
                    scrubResidual(child);
                }
            }
            for (String field : fields) {
                if (!object.has(field)) {
                    continue;
                }
                JsonNode value = object.get(field);
                if (isForbiddenKey(field)) {
                    object.remove(field);
                    continue;
                }
                String safeKey = sanitizeText(field);
                if (safeKey == null || safeKey.isBlank()
                        || SENSITIVE.matcher("\"" + safeKey + "\":").find()) {
                    safeKey = PLACEHOLDER;
                }
                if (!safeKey.equals(field)) {
                    object.remove(field);
                    String unique = safeKey;
                    int suffix = 2;
                    while (object.has(unique)) {
                        unique = safeKey + "_" + suffix++;
                    }
                    object.set(unique, value);
                }
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                JsonNode child = array.get(i);
                if (child.isTextual()) {
                    String safe = sanitizeText(child.textValue());
                    array.set(i, TextNode.valueOf(safe == null ? "" : safe));
                } else if (child.isNumber()) {
                    String raw = child.asText();
                    if (LONG_NUMBERS.matcher(raw).find() || SENSITIVE.matcher(raw).find()) {
                        array.set(i, TextNode.valueOf(PLACEHOLDER));
                    }
                } else if (child.isObject() || child.isArray()) {
                    scrubResidual(child);
                }
            }
        }
    }

    private int serializedLength(JsonNode node) {
        return serializedJson(node).length();
    }

    private String serializedJson(JsonNode node) {
        if (node == null) {
            return "";
        }
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            return node.toString();
        }
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        int end = Math.max(1, maxLength);
        if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
            if (end <= 0) {
                end = Math.min(2, value.length());
            }
        }
        return value.substring(0, end);
    }

    private static String textOf(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isNumber() || node.isBoolean()) {
            return node.asText();
        }
        return null;
    }

    private static final class AliasState {
        private final Map<String, String> originalToAlias = new LinkedHashMap<>();
        private final Map<String, String> aliasToOriginal = new LinkedHashMap<>();

        String aliasFor(String original) {
            String existing = originalToAlias.get(original);
            if (existing != null) {
                return existing;
            }
            String alias = "REF_" + (originalToAlias.size() + 1);
            originalToAlias.put(original, alias);
            aliasToOriginal.put(alias, original);
            return alias;
        }
    }

    private static final class StringLeaf {
        final ObjectNode objectParent; final String field;
        final ArrayNode arrayParent; final int index; final String value;
        private StringLeaf(ObjectNode objectParent, String field, ArrayNode arrayParent, int index, String value) {
            this.objectParent = objectParent; this.field = field;
            this.arrayParent = arrayParent; this.index = index; this.value = value;
        }
        void replace(String nextValue) {
            if (objectParent != null) { objectParent.put(field, nextValue); }
            else if (arrayParent != null) { arrayParent.set(index, TextNode.valueOf(nextValue)); }
        }
    }

    private static final class ArrayRef {
        final ArrayNode array; final int minSize; final int serializedSize;
        private ArrayRef(ArrayNode array, int minSize, int serializedSize) {
            this.array = array; this.minSize = minSize; this.serializedSize = serializedSize;
        }
    }
}
