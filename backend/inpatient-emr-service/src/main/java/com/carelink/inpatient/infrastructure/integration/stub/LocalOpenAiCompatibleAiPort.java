package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.infrastructure.integration.OutboundCallBudget;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.AiPort;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地模拟联调模式可选的真实 OpenAI 兼容 AI 适配器（默认 DeepSeek）。
 * 仅在 carelink.local-ai.enabled=true 时替换 StubAiPort；API Key 仅从环境变量读取。
 */
@Component
@ConditionalOnExpression("'${carelink.integration.mode:local-stub}' == 'local-stub' and '${carelink.local-ai.enabled:false}' == 'true'")
public class LocalOpenAiCompatibleAiPort implements AiPort {

    private static final Logger log = LoggerFactory.getLogger(LocalOpenAiCompatibleAiPort.class);
    private static final String PROMPT_VERSION = "local-openai-v1";
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {
            };

    private final LocalAiProperties properties;
    private final ObjectMapper objectMapper;

    public LocalOpenAiCompatibleAiPort(LocalAiProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 原生 Function Calling 协议：
     * 请求带 tools[{type:function,function:{name,description,parameters}}] + tool_choice=auto，
     * 模型返回 choices[0].message.tool_calls[0].function.{name,arguments}。
     */
    /** 单次模型调用预算上限 60s：配置超过上限时收敛，与联合模式及前端 AI 超时对齐。 */
    private long cappedTimeoutMs() {
        long configured = properties.getTimeoutMs() <= 0 ? 25000L : properties.getTimeoutMs();
        // 单次上限 60s 且不超单请求出站总预算剩余。
        return OutboundCallBudget.capTimeoutMs(Math.min(configured, 60_000L), "AI 模型调用");
    }

    @Override
    public AiToolCallResponse toolCall(AiToolCallRequest request) {
        String apiKey = requireApiKey();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", modelName());
        payload.put("temperature", 0);
        payload.put("tool_choice", "auto");
        List<Map<String, Object>> tools = new ArrayList<>();
        for (AiToolDefinition tool : request.tools()) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.put("parameters", tool.parametersSchema());
            tools.add(Map.of("type", "function", "function", function));
        }
        payload.put("tools", tools);
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content",
                "你是医疗平台助手。根据用户消息语义决定是否调用工具；可以连续调用多个工具完成复合任务，"
                        + "每步都会收到工具结果，信息足够后直接给出最终回答，不要重复调用同一工具查同一信息。"));
        if (request.history() == null || request.history().isEmpty()) {
            messages.add(Map.of("role", "user", "content", request.userMessage()));
        } else {
            for (AiToolMessage history : request.history()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("role", history.role());
                if ("assistant".equals(history.role()) && history.toolName() != null) {
                    item.put("content", "");
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("name", history.toolName());
                    function.put("arguments", history.arguments() == null ? "{}" : history.arguments().toString());
                    item.put("tool_calls", List.of(Map.of(
                            "id", history.toolCallId() == null ? "call_0" : history.toolCallId(),
                            "type", "function", "function", function)));
                } else if ("tool".equals(history.role())) {
                    item.put("tool_call_id", history.toolCallId() == null ? "call_0" : history.toolCallId());
                    item.put("content", history.content() == null ? "" : history.content());
                } else {
                    item.put("content", history.content() == null ? "" : history.content());
                }
                messages.add(item);
            }
        }
        payload.put("messages", messages);
        String requestJson;
        try {
            requestJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ExternalServiceException("工具调用请求构造失败");
        }
        long timeoutMs = cappedTimeoutMs();
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(timeoutMs)).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(timeoutMs));
        String rawResponse = RestClient.builder().requestFactory(requestFactory).build().post()
                .uri(URI.create(endpointUrl()))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestJson)
                .retrieve()
                .body(String.class);
        try {
            JsonNode root = objectMapper.readTree(rawResponse);
            // 与 structured 一致：优先响应 model 字段，缺失才回退配置模型名
            String responseModel = root.path("model").asText("");
            String modelVersion = responseModel.isBlank() ? modelName() : responseModel.trim();
            JsonNode message = root.path("choices").path(0).path("message");
            JsonNode toolCalls = message.path("tool_calls");
            if (!toolCalls.isArray() || toolCalls.isEmpty()) {
                String content = message.path("content").asText("");
                return new AiToolCallResponse(null, null, modelVersion,
                        content.isBlank() ? null : content, null);
            }
            JsonNode function = toolCalls.path(0).path("function");
            String name = function.path("name").asText("");
            JsonNode arguments = objectMapper.readTree(function.path("arguments").asText("{}"));
            String callId = toolCalls.path(0).path("id").asText("");
            return new AiToolCallResponse(name.isBlank() ? null : name, arguments, modelVersion,
                    null, callId.isBlank() ? null : callId);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ExternalServiceException("工具调用响应解析失败");
        }
    }

    @Override
    public AiStructuredResponse structured(AiStructuredRequest request) {
        String requestId = request == null ? null : request.requestId();
        InpatientAiScene scene = request == null ? null : request.sceneCode();
        requireRequest(requestId, scene);
        String apiKey = requireApiKey();

        JsonNode input = request.input() == null ? objectMapper.createObjectNode() : request.input();
        String inputJson;
        try {
            inputJson = objectMapper.writeValueAsString(input);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 请求构造失败");
        }
        boolean pastHistory = scene == InpatientAiScene.EMR_GENERATION
                && input.has("sources")
                && input.has("confirmedAllergyFacts");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", modelName());
        payload.put("temperature", properties.getTemperature());
        payload.put("response_format", Map.of("type", "json_object"));
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", clinicalSystemPrompt(scene, pastHistory)));
        messages.add(Map.of("role", "user", "content", "输入临床上下文 JSON：\n" + inputJson));
        payload.put("messages", messages);

        String requestJson;
        try {
            requestJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 请求构造失败");
        }

        long timeoutMs = cappedTimeoutMs();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(timeoutMs));
        RestClient restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
        String rawResponse;
        try {
            rawResponse = restClient.post()
                    .uri(URI.create(endpointUrl()))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestJson)
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (req, response) -> {
                        throw new DomainExceptions.ExternalServiceException(
                                "本地真实 AI 服务返回 HTTP " + response.getStatusCode().value());
                    })
                    .body(String.class);
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            throw new DomainExceptions.ExternalServiceException(
                    "本地真实 AI 服务返回 HTTP " + ex.getStatusCode().value());
        } catch (ResourceAccessException ex) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 请求超时或网络不可用");
        } catch (RuntimeException ex) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 请求失败");
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(rawResponse == null ? "" : rawResponse);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 返回内容无法解析为 JSON");
        }
        if (root == null || !root.isObject()) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 返回内容无法解析为 JSON");
        }
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        if (content == null || content.isBlank()) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 未返回有效内容");
        }
        String stripped = stripCodeFence(content);
        JsonNode outputNode;
        try {
            JsonNode parsed = objectMapper.readTree(stripped);
            if (parsed != null && parsed.isObject()) {
                outputNode = parsed;
            } else if (scene == InpatientAiScene.EMR_GENERATION) {
                String text = parsed != null && parsed.isTextual() ? parsed.asText() : stripped;
                ObjectNode wrapped = objectMapper.createObjectNode();
                wrapped.put("draftText", text);
                wrapped.putArray("warnings");
                outputNode = wrapped;
            } else {
                throw new DomainExceptions.ExternalServiceException("本地真实 AI 返回结果不是 JSON 对象");
            }
        } catch (DomainExceptions.ExternalServiceException ex) {
            throw ex;
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 返回内容无法解析为 JSON");
        }
        String responseModel = root.path("model").asText("");
        String modelVersion = responseModel.isBlank() ? modelName() : responseModel.trim();
        return new AiStructuredResponse(requestId, modelVersion, PROMPT_VERSION, outputNode);
    }

    @Override
    public Flux<AiStreamEvent> chatStream(AiChatRequest request) {
        String requestId = request == null ? null : request.requestId();
        InpatientAiScene scene = request == null ? null : request.sceneCode();
        requireRequest(requestId, scene);
        String apiKey = requireApiKey();
        String traceId = TraceContext.currentTraceId();

        List<Map<String, String>> messages = new ArrayList<>();
        if (request.messages() != null) {
            for (AiMessage message : request.messages()) {
                if (message == null) {
                    continue;
                }
                Map<String, String> row = new LinkedHashMap<>();
                row.put("role", message.role());
                row.put("content", message.content());
                messages.add(row);
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", modelName());
        payload.put("stream", true);
        payload.put("temperature", properties.getTemperature());
        payload.put("messages", messages);

        // 用 JDK HttpClient 流式读取（与 structured/toolCall 一致，走系统代理；Reactor Netty 在部分环境 DNS 失败）
        String requestJson;
        try {
            requestJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new DomainExceptions.ExternalServiceException("流式请求序列化失败");
        }
        return Flux.create(sink -> {
            Thread.ofVirtual().start(() -> {
                try {
                    HttpClient client = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(10)).build();
                    java.net.http.HttpRequest httpRequest = java.net.http.HttpRequest.newBuilder()
                            .uri(URI.create(endpointUrl()))
                            .timeout(Duration.ofMillis(OutboundCallBudget.capTimeoutMs(60_000L, "AI 流式调用"))) // 流式单次上限 60s 且不超请求总预算
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                            .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(requestJson))
                            .build();
                    java.net.http.HttpResponse<java.util.stream.Stream<String>> response =
                            client.send(httpRequest, java.net.http.HttpResponse.BodyHandlers.ofLines());
                    if (response.statusCode() >= 400) {
                        sink.error(new DomainExceptions.ExternalServiceException(
                                "本地真实 AI 服务返回 HTTP " + response.statusCode()));
                        return;
                    }
                    try (java.util.stream.Stream<String> lines = response.body()) {
                        lines.forEach(line -> {
                            if (sink.isCancelled()) return;
                            String trimmed = line.trim();
                            if (!trimmed.startsWith("data:")) return;
                            String data = trimmed.substring(5).trim();
                            if (data.isEmpty()) return;
                            if ("[DONE]".equals(data)) {
                                sink.next(new AiStreamEvent("done", requestId, null, "stop", null, traceId, modelName()));
                                return;
                            }
                            try {
                                JsonNode node = objectMapper.readTree(data);
                                String delta = node.path("choices").path(0).path("delta")
                                        .path("content").asText("");
                                if (!delta.isEmpty()) {
                                    String chunkModel = node.path("model").asText("");
                                    sink.next(new AiStreamEvent("delta", requestId, delta, null, null, traceId,
                                            chunkModel.isBlank() ? modelName() : chunkModel.trim()));
                                }
                            } catch (JsonProcessingException ignored) {
                            }
                        });
                    }
                    sink.complete();
                } catch (Exception ex) {
                    log.warn("local ai stream failed: {}", ex.getClass().getSimpleName());
                    sink.error(new DomainExceptions.ExternalServiceException("本地真实 AI 流式请求失败"));
                }
            });
        });
    }

    private Mono<AiStreamEvent> toStreamEvent(String requestId, String traceId, ServerSentEvent<String> sse) {
        String data = sse == null || sse.data() == null ? "" : sse.data().trim();
        if (data.isEmpty()) {
            return Mono.empty();
        }
        if ("[DONE]".equals(data)) {
            return Mono.just(new AiStreamEvent("done", requestId, null, "stop", null, traceId));
        }
        try {
            JsonNode node = objectMapper.readTree(data);
            String delta = node.path("choices").path(0).path("delta").path("content").asText("");
            if (delta == null || delta.isEmpty()) {
                return Mono.empty();
            }
            return Mono.just(new AiStreamEvent("delta", requestId, delta, null, null, traceId));
        } catch (JsonProcessingException ex) {
            return Mono.error(new DomainExceptions.ExternalServiceException("本地真实 AI 事件流无法解析"));
        }
    }

    private static void requireRequest(String requestId, InpatientAiScene sceneCode) {
        if (requestId == null || requestId.isBlank() || sceneCode == null) {
            throw new DomainExceptions.ValidationException("AI 请求缺少 requestId 或 sceneCode");
        }
    }

    private String requireApiKey() {
        String key = properties.getApiKey();
        if (key == null || key.isBlank()) {
            throw new DomainExceptions.ExternalServiceException("本地真实 AI 未配置 API Key");
        }
        return key.trim();
    }

    private String endpointUrl() {
        String base = properties.getBaseUrl();
        if (base == null || base.isBlank()) {
            base = "https://api.deepseek.com/v1";
        }
        base = base.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/chat/completions";
    }

    private String modelName() {
        String model = properties.getModel();
        return model == null || model.isBlank() ? "deepseek-chat" : model.trim();
    }

    private static String stripCodeFence(String content) {
        String trimmed = content == null ? "" : content.trim();
        if (!trimmed.startsWith("```")) {
            return trimmed;
        }
        int newline = trimmed.indexOf('\n');
        if (newline >= 0) {
            trimmed = trimmed.substring(newline + 1);
        } else {
            String withoutPrefix = trimmed.substring(3);
            int brace = withoutPrefix.indexOf('{');
            trimmed = brace >= 0 ? withoutPrefix.substring(brace) : withoutPrefix;
        }
        trimmed = trimmed.trim();
        if (trimmed.endsWith("```")) {
            trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
        }
        return trimmed;
    }

    private static String clinicalSystemPrompt(InpatientAiScene scene, boolean pastHistory) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是严谨的中文临床病历与辅助决策 AI 助手。必须严格遵守：\n")
                .append("1. 严格基于输入 JSON 中的脱敏事实输出，严禁编造输入中未出现的疾病、手术、检验结果、用药或过敏史；\n")
                .append("2. 若 allergyStatus 为 \"UNKNOWN\"，严禁输出“无过敏”“无已知过敏”“平素体健”等结论；待核实项不得写成已确认事实；\n")
                .append("3. 仅输出合法 JSON 对象，不要输出 Markdown 代码块围栏或额外解释。\n");
        if (pastHistory) {
            prompt.append("本次任务为既往史提取：请严格按时间轴（visitOrder 从早到近，注明日期/次序）整理既往史，遵循越近越详细、越远越精简的梯度规则：")
                    .append("DETAILED（最近一次，recencyRank=1）详写近况、用药、诊断与处置；")
                    .append("SUMMARY（近期，recencyRank=2~3）概括慢病、手术与主要用药；")
                    .append("BRIEF（早期，recencyRank>=4）一句带过核心病种或手术；")
                    .append("同一慢病以最近一次为准，仅依据 confirmedAllergyFacts 写出过敏史结论。")
                    .append("输出 JSON 格式：{\"draftText\":\"...\",\"warnings\":[]}");
            return prompt.toString();
        }
        switch (scene) {
            case EMR_GENERATION -> prompt.append("本次任务为病历草稿生成（EMR_GENERATION）。请输出多章节结构化 JSON：")
                    .append("{\"draftText\":\"...\",\"sections\":{\"chiefComplaint\":\"...\",\"presentIllness\":\"...\",\"pastHistory\":\"...\",\"auxiliaryExam\":\"...\",\"diagnosis\":\"...\",\"treatmentPlan\":\"...\"},\"warnings\":[]}。")
                    .append("若输入包含 exams（检查检验）、labs（检验）、prescriptions（门诊处方）或 activeOrders（住院用药医嘱），必须将检查检验项目与结果如实写入 auxiliaryExam，将处方与用药医嘱如实写入 treatmentPlan，严禁在已有处方或检查时写“未开立处方/未查”，也严禁虚构未开立项目或药品。")
                    .append("严禁编造生命体征、未查检验结果或 UNKNOWN 过敏结论。");
            case ORDER_REVIEW -> prompt.append("本次任务为医嘱预审（ORDER_REVIEW）。输出 JSON 格式：{\"explanation\":\"...\",\"warnings\":[]}");
            case DOCTOR_INTENT -> prompt.append("本次任务为医生意图解析（DOCTOR_INTENT）：把医生一段话拆成多个独立任务，一条医嘱一个动作，不要合并、不要遗漏。\n")
                    .append("输出 JSON：{\"actions\":[{\"type\":\"动作类型\",\"label\":\"中文任务名\",\"parameters\":{}}],\"warnings\":[]}\n")
                    .append("type 只能取五种：CREATE_ORDER_DRAFT（开医嘱）、APPLY_PATHWAY（临床路径）、GENERATE_EMR（起草病历）、PREPARE_DISCHARGE（准备出院）、QUERY（查询）。\n")
                    .append("CREATE_ORDER_DRAFT 的 parameters 必须含：itemName（项目名，不带途径频次）、orderType（LONG长期/STAT临时/PRN备用）、itemType（DRUG药品/EXAM检查/LAB检验）、routeCode（PO口服/IVGTT静脉滴注/IVP静脉注射/IM肌注/SC皮下/INH雾化，未提及留空）、frequencyCode（QD每日一次/BID每日两次/TID每日三次/QOD隔日/Q4H/Q6H/Q8H/Q12H/QN每晚，未提及留空）、durationDays（疗程天数整数，如输液5天填5，未提及留空）、segment（原文片段）。\n")
                    .append("示例输入 utterance=\"开立头孢曲松钠静脉滴注每日一次长期医嘱；口服阿司匹林每日一次长期医嘱；复查血常规临时医嘱\"\n")
                    .append("示例输出：{\"actions\":[{\"type\":\"CREATE_ORDER_DRAFT\",\"label\":\"开立长期医嘱：头孢曲松钠\",\"parameters\":{\"itemName\":\"头孢曲松钠\",\"orderType\":\"LONG\",\"itemType\":\"DRUG\",\"routeCode\":\"IV\",\"frequencyCode\":\"QD\",\"segment\":\"开立头孢曲松钠静脉滴注每日一次长期医嘱\"}},{\"type\":\"CREATE_ORDER_DRAFT\",\"label\":\"开立长期医嘱：阿司匹林\",\"parameters\":{\"itemName\":\"阿司匹林\",\"orderType\":\"LONG\",\"itemType\":\"DRUG\",\"routeCode\":\"PO\",\"frequencyCode\":\"QD\",\"segment\":\"口服阿司匹林每日一次长期医嘱\"}},{\"type\":\"CREATE_ORDER_DRAFT\",\"label\":\"开立临时医嘱：血常规\",\"parameters\":{\"itemName\":\"血常规\",\"orderType\":\"STAT\",\"itemType\":\"LAB\",\"routeCode\":\"\",\"frequencyCode\":\"\",\"segment\":\"复查血常规临时医嘱\"}}],\"warnings\":[]}\n")
                    .append("原文没提到的剂量、途径、频次不要编造，留空并在 warnings 说明。");
            case INPATIENT_DOCTOR_RANK -> prompt.append("本次任务为住院医生匹配排序（INPATIENT_DOCTOR_RANK）：根据患者诊断、病情严重度、医保/经济情况与候选医生职称、专科、工作量综合排序。\n")
                    .append("原则：病情危重/疑难优先主任/主治；病情平稳且自费或医保报销低的患者，优先住院医师/主治以控制费用，避免过度医疗；专科匹配优先；工作量过高降权。不得因经济情况降低必要诊疗质量。\n")
                    .append("输出 JSON：{\"ranking\":[{\"doctorId\":\"候选ID\",\"reason\":\"匹配理由\"}],\"warnings\":[]}，只能使用输入 candidates 中的 doctorId。");
            case HANDOVER_SUMMARY -> prompt.append("本次任务为交班汇总（HANDOVER_SUMMARY）。输出 JSON 格式：{\"items\":[{\"encounterId\":\"...\",\"recommendation\":\"...\"}]}");
            case NURSE_TASK_ASSIGN -> prompt.append("本次任务为护士派工推荐（NURSE_TASK_ASSIGN）。根据候选护士待执行任务数、已完成数与工作量点数，结合任务描述排序：优先待执行少、工作量低者，避免过载，兼顾公平。只能使用输入候选 nurseId。输出 JSON：{\"ranking\":[{\"nurseId\":\"...\",\"reason\":\"...\"}],\"warnings\":[]}");
            case EMR_CHAT -> prompt.append("本次任务为临床 AI 助手对话（EMR_CHAT）。")
                    .append("当输入包含 question 与 toolData 时，只回答 question 所问的那一方面，answerScope 非 full 时 toolData 已按问题裁剪，回答控制在 1-3 句，不要补充 toolData 之外的信息、不要罗列无关字段、不要加免责套话；")
                    .append("toolData 未包含的信息明确说明未找到或需核实，不得编造；过敏状态未知时不得说无过敏；未核实或样例数据必须标注未核实。")
                    .append("回答必须全中文：不得出现英文状态码、字段名或内部标识（如 UNKNOWN、UNACKED、ACTIVE、medications、activeOrders、PROTOTYPE_SAMPLE），一律转成中文（未知待核实、危急值待处理、执行中、当前用药、未核实样例）；医学通用缩写和药品英文名除外。不要使用 Markdown 加粗符号。\n")
                    .append("当 toolData 含 clinicalOverview（vitalSigns/latestRecord/recentRecords/activeOrders/medications/diagnostics/criticalValues）时，基于这些字段回答病情、严重程度、用药、检验等问题；")
                    .append("未记录字段明确说明未记录，不得编造；样例或未核实数据标注未核实；有待处理危急值时提示及时核实；")
                    .append("严重程度判断需客观列出异常指标并建议结合床旁评估，不得给出确定性诊断。\n")
                    .append("当输入仅包含 message（无 question）时，按 message 的对话或摘要要求处理，不要破坏现有对话与摘要。\n")
                    .append("输出 JSON 格式：{\"reply\":\"...\",\"warnings\":[]}；\"reply\" 字段填写面向医生的最终回答正文，warnings 列出不确定性。");
            default -> prompt.append("请输出符合当前临床场景的结构化 JSON 对象。");
        }
        return prompt.toString();
    }
}
