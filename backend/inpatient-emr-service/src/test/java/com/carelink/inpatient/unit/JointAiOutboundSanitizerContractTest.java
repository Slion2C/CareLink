package com.carelink.inpatient.unit;

import com.carelink.inpatient.application.port.AiPort.AiChatRequest;
import com.carelink.inpatient.application.port.AiPort.AiMessage;
import com.carelink.inpatient.application.port.AiPort.AiStreamEvent;
import com.carelink.inpatient.application.port.AiPort.AiStructuredRequest;
import com.carelink.inpatient.application.port.AiPort.AiStructuredResponse;
import com.carelink.inpatient.application.port.AiPort.InpatientAiScene;
import com.carelink.inpatient.infrastructure.integration.joint.AiInternalFeignClient;
import com.carelink.inpatient.infrastructure.integration.joint.JointAiAdapter;
import com.carelink.inpatient.infrastructure.integration.joint.RemoteEnvelope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.AbstractClientHttpRequest;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 余组 AI-001 / AI-002 契约对齐红灯测试（逐字对照 upstream/yu a765f76 AiService.java）。
 * 覆盖：SENSITIVE 正则、48000 长度上限、6 个沈组结构化场景必传字段、
 * draft -> draftText 与 candidateId/bedId/encounterId 别名还原、chatStream 脱敏与 promptVersion 兼容。
 */
class JointAiOutboundSanitizerContractTest {

    // 与 upstream/yu backend/carelink-yu/src/main/java/org/carelink/yu/ai/AiService.java:94 完全一致
    private static final Pattern YU_SENSITIVE = Pattern.compile(
            "(?i)\"(?:password|token|realName|patientName|doctorName|employeeNo|idCard|phone|address|apiKey|patientId|userId)\"\\s*:|"
                    + "1[3-9]\\d{9}|\\d{17}[\\dX]|[\\w.-]+@[\\w.-]+|(?:姓名|身份证|住址|手机号)[:：]|sk-[a-z0-9]{12,}");

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void emrGenerationSanitizesSnowflakeIdsOrderNosPiiAndAdaptsInputOutput() {
        AiInternalFeignClient ai = mock(AiInternalFeignClient.class);
        when(ai.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "recordType", "sections[]", "evidenceRefs[]");
            ObjectNode yuOut = objectMapper.createObjectNode();
            yuOut.put("draft", "现病史：患者今日症状平稳，继续观察。");
            yuOut.putArray("missingFields");
            yuOut.putArray("warnings");
            yuOut.putArray("evidenceRefs");
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "emr_generation-v2", yuOut));
        });
        JointAiAdapter adapter = new JointAiAdapter(ai, objectMapper, (WebClient) null, "", "");

        ObjectNode original = objectMapper.createObjectNode();
        original.put("consultationId", "2137800883052281858");
        original.put("encounterId", 2137800883052281859L);
        original.put("patientId", "10001");
        original.put("userId", "2001");
        original.put("patientName", "张心内");
        original.put("doctorName", "王建军");
        original.put("employeeNo", "D001");
        original.put("recordType", "DAILY_COURSE");
        original.put("chiefComplaint",
                "手机号：13812345678，身份证：11010119900101123X，邮箱 test.user@example.com，住址：北京市朝阳区，密钥 sk-abcdefghijkl1234");
        ArrayNode exams = original.putArray("exams");
        exams.addObject()
                .put("orderId", "2137800883052281860")
                .put("orderNo", "EO202612271338307849C1835")
                .put("summary", "门诊检查(EO202612271338307849C1835): 血常规白细胞 11.2");
        ArrayNode prescriptions = original.putArray("prescriptions");
        prescriptions.addObject()
                .put("prescriptionId", "2137800883052281861")
                .put("prescriptionNo", "CF202612272137191299621687298")
                .put("summary", "门诊处方(CF202612272137191299621687298): 阿莫西林胶囊");
        ArrayNode history = original.putArray("history");
        history.addObject()
                .put("kind", "EMR")
                .put("ref", "EMR-2137800883052281862")
                .put("excerpt", "姓名：李四 既往体健");
        String originalSnapshot = original.toString();

        AiStructuredResponse response = adapter.structured(new AiStructuredRequest(
                "trace-emr-1", InpatientAiScene.EMR_GENERATION, "1", original));

        // 1. 不得原地修改调用方传入的 ObjectNode
        assertThat(original.toString()).isEqualTo(originalSnapshot);
        // 2. 余组输出的 draft 必须同步映射为沈组读取的 draftText，且保留原 draft
        assertThat(response.output().path("draftText").asText()).isEqualTo("现病史：患者今日症状平稳，继续观察。");
        assertThat(response.output().path("draft").asText()).isEqualTo("现病史：患者今日症状平稳，继续观察。");

        ArgumentCaptor<AiStructuredRequest> captor = ArgumentCaptor.forClass(AiStructuredRequest.class);
        verify(ai).structured(captor.capture());
        String sentJson = captor.getValue().input().toString();
        assertThat(sentJson).doesNotContain("13812345678");
        assertThat(sentJson).doesNotContain("11010119900101123X");
        assertThat(sentJson).doesNotContain("test.user@example.com");
        assertThat(sentJson).doesNotContain("sk-abcdefghijkl1234");
        assertThat(sentJson).doesNotContain("2137800883052281858");
        assertThat(sentJson).doesNotContain("2137800883052281859");
        assertThat(sentJson).doesNotContain("EO202612271338307849C1835");
        assertThat(sentJson).doesNotContain("CF202612272137191299621687298");
    }

    @Test
    void historyToolEmrGenerationWithoutRecordTypeAlsoPassesYuValidation() {
        AiInternalFeignClient ai = mock(AiInternalFeignClient.class);
        when(ai.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "recordType", "sections[]", "evidenceRefs[]");
            ObjectNode yuOut = objectMapper.createObjectNode();
            yuOut.put("draft", "既往史：高血压病史 5 年。");
            yuOut.putArray("missingFields");
            yuOut.putArray("warnings");
            yuOut.putArray("evidenceRefs");
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "emr_generation-v2", yuOut));
        });
        JointAiAdapter adapter = new JointAiAdapter(ai, objectMapper, (WebClient) null, "", "");

        ObjectNode input = objectMapper.createObjectNode();
        input.put("allergyStatus", "NO_KNOWN_ALLERGY");
        input.putArray("sources").addObject()
                .put("recordId", "2137800883052281870")
                .put("recordType", "OUTPATIENT_INITIAL")
                .put("title", "门诊初诊病历")
                .put("excerpt", "高血压病史 5 年");
        input.putArray("confirmedAllergyFacts").add("无已知过敏");

        AiStructuredResponse response = adapter.structured(new AiStructuredRequest(
                "k02-past-history-10001", InpatientAiScene.EMR_GENERATION, "1", input));

        assertThat(response.output().path("draftText").asText()).isEqualTo("既往史：高血压病史 5 年。");
    }

    @Test
    void emrGenerationPreservesStructuredSectionObjectsAndSanitizesContent() {
        AiInternalFeignClient ai = mock(AiInternalFeignClient.class);
        when(ai.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "recordType", "sections[]", "evidenceRefs[]");
            JsonNode sections = req.input().path("sections");
            assertThat(sections.size()).isEqualTo(2);
            assertThat(sections.get(0).isObject()).isTrue();
            assertThat(sections.get(0).path("code").asText()).isEqualTo("chiefComplaint");
            assertThat(sections.get(0).path("title").asText()).isEqualTo("主诉");
            assertThat(sections.get(0).path("content").asText()).contains("反复胸闷").doesNotContain("13812345678");
            assertThat(req.input().has("allowedTools")).isFalse();
            assertThat(req.input().path("evidenceRefs").size()).isGreaterThanOrEqualTo(2);
            ObjectNode yuOut = objectMapper.createObjectNode();
            yuOut.put("draft", "主诉：反复胸闷 3 天。");
            yuOut.putArray("missingFields");
            yuOut.putArray("warnings");
            yuOut.putArray("evidenceRefs").add(req.input().path("evidenceRefs").get(0).asText());
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "emr_generation-v2", yuOut));
        });
        JointAiAdapter adapter = new JointAiAdapter(ai, objectMapper, (WebClient) null, "", "");

        ObjectNode input = objectMapper.createObjectNode();
        input.put("consultationId", "2137800883052281858");
        input.put("recordType", "DAILY_COURSE");
        ArrayNode sections = input.putArray("sections");
        sections.addObject().put("code", "chiefComplaint").put("title", "主诉").put("content", "反复胸闷，手机号：13812345678");
        sections.addObject().put("code", "presentIllness").put("title", "现病史").put("content", "活动后加重");
        input.putArray("guidelineHits").addObject().put("docCode", "CAP-2026").put("title", "肺炎指南");
        input.putArray("history").addObject().put("kind", "EMR").put("ref", "EMR-1").put("excerpt", "既往体健");
        input.putArray("allowedTools").add("get_patient_allergies");
        input.putArray("evidenceRefs");

        AiStructuredResponse response = adapter.structured(new AiStructuredRequest(
                "tr-sections-obj", InpatientAiScene.EMR_GENERATION, "1", input));

        assertThat(response.output().path("draftText").asText()).isEqualTo("主诉：反复胸闷 3 天。");
    }

    @Test
    void allOtherShenStructuredScenesMatchYuRequiredFieldsAndRestoreAliasedIds() {
        // 1) DOCTOR_INTENT
        AiInternalFeignClient intentClient = mock(AiInternalFeignClient.class);
        when(intentClient.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "text", "allowedActions");
            ObjectNode out = objectMapper.createObjectNode();
            out.put("intent", "CREATE_ORDER_DRAFT");
            out.putArray("actions").addObject().put("type", "CREATE_ORDER_DRAFT");
            out.put("needsConfirmation", true);
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "doctor_intent-v1", out));
        });
        ObjectNode intentIn = objectMapper.createObjectNode();
        intentIn.put("encounterId", "2137800883052281900");
        intentIn.put("utterance", "给患者开立长期医嘱阿司匹林");
        AiStructuredResponse intentResp = new JointAiAdapter(intentClient, objectMapper, (WebClient) null, "", "")
                .structured(new AiStructuredRequest("tr-intent", InpatientAiScene.DOCTOR_INTENT, "1", intentIn));
        assertThat(intentResp.output().path("needsConfirmation").asBoolean()).isTrue();

        // 2) INPATIENT_DOCTOR_RANK（校验 constraints + candidates[].candidateId + 返回还原 doctorId）
        String rawDoctorId = "2137800883052281901";
        AiInternalFeignClient rankClient = mock(AiInternalFeignClient.class);
        when(rankClient.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "candidates", "constraints");
            String sentCandidateId = req.input().path("candidates").get(0).path("candidateId").asText("");
            assertThat(sentCandidateId).isNotBlank().isNotEqualTo(rawDoctorId);
            ObjectNode out = objectMapper.createObjectNode();
            out.putArray("ranked").addObject()
                    .put("candidateId", sentCandidateId)
                    .put("rank", 1)
                    .put("reason", "专科匹配且负荷较低");
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "inpatient_doctor_rank-v1", out));
        });
        ObjectNode rankIn = objectMapper.createObjectNode();
        rankIn.put("encounterId", "2137800883052281900");
        rankIn.putObject("patient").put("diagnosisName", "冠心病");
        rankIn.putArray("candidates").addObject()
                .put("doctorId", rawDoctorId)
                .put("title", "主任医师")
                .put("ruleScore", 88);
        AiStructuredResponse rankResp = new JointAiAdapter(rankClient, objectMapper, (WebClient) null, "", "")
                .structured(new AiStructuredRequest("tr-rank", InpatientAiScene.INPATIENT_DOCTOR_RANK, "1", rankIn));
        JsonNode rankedRow = rankResp.output().path("ranked").get(0);
        assertThat(rankedRow.path("doctorId").asText()).isEqualTo(rawDoctorId);
        assertThat(rankedRow.path("candidateId").asText()).isEqualTo(rawDoctorId);

        // 3) PATHWAY_RECOMMEND（校验 context + 返回还原雪花 bedId）
        String rawBedId = "2137800883052281902";
        AiInternalFeignClient pathwayClient = mock(AiInternalFeignClient.class);
        when(pathwayClient.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "candidates", "context");
            String sentBedId = req.input().path("candidates").get(0).path("bedId").asText("");
            assertThat(sentBedId).isNotBlank().isNotEqualTo(rawBedId);
            ObjectNode out = objectMapper.createObjectNode();
            out.putArray("recommendations").addObject()
                    .put("bedId", sentBedId)
                    .put("reason", "同科室空床");
            out.putArray("warnings");
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "pathway_recommend-v1", out));
        });
        ObjectNode pathwayIn = objectMapper.createObjectNode();
        pathwayIn.put("encounterId", "2137800883052281900");
        pathwayIn.put("recommendationType", "BED_TRANSFER");
        pathwayIn.putObject("patient").put("diagnosisName", "急性支气管炎");
        pathwayIn.putArray("candidates").addObject().put("bedId", rawBedId).put("ruleScore", 90);
        AiStructuredResponse pathwayResp = new JointAiAdapter(pathwayClient, objectMapper, (WebClient) null, "", "")
                .structured(new AiStructuredRequest("tr-bed", InpatientAiScene.PATHWAY_RECOMMEND, "1", pathwayIn));
        assertThat(pathwayResp.output().path("recommendations").get(0).path("bedId").asText()).isEqualTo(rawBedId);

        // 4) ORDER_REVIEW（校验 evidenceRefs + warnings -> explanation）
        AiInternalFeignClient reviewClient = mock(AiInternalFeignClient.class);
        when(reviewClient.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "items", "allergyStatus", "evidenceRefs");
            ObjectNode out = objectMapper.createObjectNode();
            out.putArray("warnings").add("青霉素过敏者慎用阿莫西林");
            out.putArray("missingFields");
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "order_review-v1", out));
        });
        ObjectNode reviewIn = objectMapper.createObjectNode();
        reviewIn.put("encounterId", "2137800883052281900");
        reviewIn.put("allergyStatus", "HAS_ALLERGY");
        reviewIn.putArray("items").addObject().put("itemName", "阿莫西林胶囊");
        AiStructuredResponse reviewResp = new JointAiAdapter(reviewClient, objectMapper, (WebClient) null, "", "")
                .structured(new AiStructuredRequest("tr-rev", InpatientAiScene.ORDER_REVIEW, "1", reviewIn));
        assertThat(reviewResp.output().path("explanation").asText()).contains("青霉素过敏者慎用阿莫西林");

        // 5) HANDOVER_SUMMARY（校验雪花 encounterId/wardId 脱敏与回传还原）
        String rawEncounterId = "2137800883052281903";
        AiInternalFeignClient handoverClient = mock(AiInternalFeignClient.class);
        when(handoverClient.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "handoverItems", "shiftCode");
            String sentEncounterId = req.input().path("handoverItems").get(0).path("encounterId").asText("");
            assertThat(sentEncounterId).isNotBlank().isNotEqualTo(rawEncounterId);
            ObjectNode out = objectMapper.createObjectNode();
            out.put("summary", "夜班交班平稳");
            out.putArray("missingFields");
            out.putArray("items").addObject()
                    .put("encounterId", sentEncounterId)
                    .put("recommendation", "持续心电监护");
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "handover_summary-v1", out));
        });
        ObjectNode handoverIn = objectMapper.createObjectNode();
        handoverIn.put("wardId", "2137800883052281999");
        handoverIn.put("shiftCode", "NIGHT");
        handoverIn.putArray("handoverItems").addObject()
                .put("encounterId", rawEncounterId)
                .put("situation", "患者家属手机号：13900001111 夜间平稳");
        AiStructuredResponse handoverResp = new JointAiAdapter(handoverClient, objectMapper, (WebClient) null, "", "")
                .structured(new AiStructuredRequest("tr-handover", InpatientAiScene.HANDOVER_SUMMARY, "1", handoverIn));
        assertThat(handoverResp.output().path("items").get(0).path("encounterId").asText())
                .isEqualTo(rawEncounterId);
    }

    @Test
    void oversizedStructuredPayloadIsTruncatedWithin48000CharsAndValidJson() {
        AiInternalFeignClient ai = mock(AiInternalFeignClient.class);
        when(ai.structured(any())).thenAnswer(invocation -> {
            AiStructuredRequest req = invocation.getArgument(0);
            assertYuValidate(req.requestId(), req.input());
            assertYuRequiredFields(req.input(), "recordType", "sections[]", "evidenceRefs[]");
            ObjectNode out = objectMapper.createObjectNode();
            out.put("draft", "已生成精简草稿");
            out.putArray("missingFields");
            out.putArray("warnings");
            out.putArray("evidenceRefs");
            return ok(new AiStructuredResponse(req.requestId(), "deepseek-chat", "emr_generation-v2", out));
        });
        JointAiAdapter adapter = new JointAiAdapter(ai, objectMapper, (WebClient) null, "", "");

        ObjectNode huge = objectMapper.createObjectNode();
        huge.put("recordType", "DAILY_COURSE");
        huge.put("presentIllness", "胸闷气短持续观察。".repeat(7000));
        ArrayNode history = huge.putArray("history");
        for (int i = 0; i < 40; i++) {
            history.addObject().put("kind", "EMR").put("ref", "H-" + i).put("excerpt", "历史病程摘录。".repeat(120));
        }

        AiStructuredResponse response = adapter.structured(new AiStructuredRequest(
                "tr-huge", InpatientAiScene.EMR_GENERATION, "1", huge));
        assertThat(response.output().path("draftText").asText()).isEqualTo("已生成精简草稿");
    }

    @Test
    void chatStreamSanitizesMessagesNormalizesPromptVersionAndCapsLength() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        WebClient webClient = WebClient.builder().exchangeFunction(request -> {
            captureRequestBody(request, capturedBody);
            ClientResponse response = ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                    .body("event: delta\ndata: {\"delta\":\"好的\"}\n\nevent: done\ndata: {\"finishReason\":\"stop\"}\n\n")
                    .build();
            return Mono.just(response);
        }).build();
        JointAiAdapter adapter = new JointAiAdapter(null, objectMapper, webClient, "", "");

        String dirtyPrompt = "上下文：{\"userId\":\"2001\",\"patientId\":\"10001\",\"encounterId\":\"2137800883052281858\","
                + "\"phone\":\"13800138000\",\"note\":\"姓名：张三 邮箱 a@b.com sk-1234567890abcdef\"} "
                + "请整理病情要点。".repeat(7000);

        List<AiStreamEvent> events = adapter.chatStream(new AiChatRequest(
                "tr-chat-1", InpatientAiScene.EMR_CHAT, List.of(new AiMessage("user", dirtyPrompt)), "1"))
                .collectList()
                .block(Duration.ofSeconds(5));

        assertThat(events).isNotEmpty();
        assertThat(capturedBody.get()).isNotBlank();
        JsonNode sent = objectMapper.readTree(capturedBody.get());
        String reqId = sent.path("requestId").asText("");
        assertThat(reqId).matches("[A-Za-z0-9_.:-]{1,64}");
        JsonNode promptVersion = sent.get("promptVersion");
        assertThat(promptVersion == null || promptVersion.isNull() || "emr_chat-v1".equals(promptVersion.asText()))
                .as("EMR_CHAT promptVersion 须为空或 emr_chat-v1 以通过余组 AiService.check")
                .isTrue();
        JsonNode messages = sent.path("messages");
        assertThat(messages.isArray()).isTrue();
        assertThat(messages.size()).isBetween(1, 30);
        String messagesPayload = messages.toString();
        assertThat(messagesPayload.length()).isLessThanOrEqualTo(42000);
        assertThat(YU_SENSITIVE.matcher(messagesPayload).find())
                .as("chatStream 出站内容不得命中余组 SENSITIVE 正则")
                .isFalse();
    }

    private static void assertYuValidate(String requestId, JsonNode input) {
        assertThat(requestId).isNotNull().matches("[A-Za-z0-9_.:-]{1,64}");
        assertThat(input).isNotNull();
        assertThat(input.isObject()).isTrue();
        String serialized = input.toString();
        assertThat(serialized.length()).as("输入 JSON 序列化长度不得超过余组 48000 上限").isLessThanOrEqualTo(48000);
        assertThat(YU_SENSITIVE.matcher(serialized).find())
                .as("出站 JSON 命中余组 SENSITIVE 正则：%s", serialized)
                .isFalse();
    }

    private static void assertYuRequiredFields(JsonNode input, String... specs) {
        for (String spec : specs) {
            String field = spec.replaceAll("[^a-zA-Z]", "");
            assertThat(input.hasNonNull(field))
                    .as("缺少余组必传字段 %s", field)
                    .isTrue();
            if (spec.endsWith("[]")) {
                assertThat(input.path(field).isArray())
                        .as("余组字段 %s 须为数组", field)
                        .isTrue();
            }
        }
    }

    private static RemoteEnvelope<AiStructuredResponse> ok(AiStructuredResponse data) {
        return new RemoteEnvelope<>(200, "ok", data, "trace", "2026-12-29T00:00:00Z");
    }

    private static void captureRequestBody(ClientRequest request, AtomicReference<String> target) {
        StringBuilder sb = new StringBuilder();
        ClientHttpRequest mockHttpRequest = new AbstractClientHttpRequest() {
            @Override
            public HttpMethod getMethod() {
                return request.method();
            }

            @Override
            public URI getURI() {
                return request.url();
            }

            @Override
            public org.springframework.core.io.buffer.DataBufferFactory bufferFactory() {
                return org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance;
            }

            @Override
            protected void applyHeaders() {
            }

            @Override
            protected void applyCookies() {
            }

            @Override
            public Mono<Void> writeWith(org.reactivestreams.Publisher<? extends DataBuffer> body) {
                return DataBufferUtils.join(Flux.from(body))
                        .doOnNext(buf -> {
                            byte[] bytes = new byte[buf.readableByteCount()];
                            buf.read(bytes);
                            DataBufferUtils.release(buf);
                            sb.append(new String(bytes, StandardCharsets.UTF_8));
                            target.set(sb.toString());
                        })
                        .then();
            }

            @Override
            public Mono<Void> writeAndFlushWith(
                    org.reactivestreams.Publisher<? extends org.reactivestreams.Publisher<? extends DataBuffer>> body) {
                return writeWith(Flux.from(body).flatMap(Flux::from));
            }

            @Override
            public <T> T getNativeRequest() {
                return null;
            }

            @Override
            public Mono<Void> setComplete() {
                return Mono.empty();
            }
        };
        request.body().insert(mockHttpRequest, new org.springframework.web.reactive.function.BodyInserter.Context() {
            @Override
            public List<org.springframework.http.codec.HttpMessageWriter<?>> messageWriters() {
                return ExchangeStrategies.withDefaults().messageWriters();
            }

            @Override
            public java.util.Optional<org.springframework.http.server.reactive.ServerHttpRequest> serverRequest() {
                return java.util.Optional.empty();
            }

            @Override
            public java.util.Map<String, Object> hints() {
                return java.util.Map.of();
            }
        }).block(Duration.ofSeconds(5));
    }
}
