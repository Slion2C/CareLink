package com.carelink.inpatient.infrastructure.config;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.carelink.inpatient.application.config.ConfigJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
class DemoEmrAndOutpatientSeeder {
    private final DemoSeedSqlSupport support;
    DemoEmrAndOutpatientSeeder(DemoSeedSqlSupport support) {
        this.support = support;
    }
    void seedEmrSamples(LocalDate today, LocalDateTime now) {
        Long e3 = support.seedEncounterId(3, "IP-DEMO-003");
        if (e3 == null) {
            return;
        }
        EmrRef admission = upsertEmrRecord(
                e3, 10004L, 1301, "EMR-DEMO-INP-10004-ADM", "ADMISSION", "TPL_ADMISSION",
                "入院记录（急性冠脉综合征）", today.minusDays(4), 1,
                "SIGNED", "SIGNED", "ON_TIME",
                "入院24小时内完成", DemoSeedSqlSupport.shanghaiAt(today.minusDays(4), 11, 0).plusHours(24),
                null, DemoSeedSqlSupport.shanghaiAt(today.minusDays(4), 12, 0), DemoSeedSqlSupport.DEMO_DOCTOR_ID, null,
                "SIGNED", List.of(
                        new DemoSection("chiefComplaint", "主诉", "发作性胸痛 1 天。"),
                        new DemoSection("presentIllness", "现病史",
                                "患者 1 天前静息时出现胸骨后压榨样疼痛，持续约 20 分钟，伴大汗、恶心，休息后稍缓解。"),
                        new DemoSection("pastHistory", "既往史",
                                "既往高血压病史 8 年，规律服用氨氯地平；否认糖尿病及药物过敏史。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 36.5℃，脉搏 82 次/分，血压 146/88 mmHg，双肺呼吸音清，心律齐。"),
                        new DemoSection("diagnosis", "初步诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "完善心电图、心肌酶及冠脉评估，予抗血小板、调脂及心电监护治疗。")
                ), now
        );
        upsertEmrRecord(
                e3, 10004L, 1302, "EMR-DEMO-INP-10004-FIRST", "FIRST_COURSE", "TPL_FIRST_COURSE",
                "首次病程记录（待主治签审）", today.minusDays(4), 1,
                "PENDING_SIGN", "ATTENDING_REVIEW", "ON_TIME",
                "首次病程记录 8 小时内完成", DemoSeedSqlSupport.shanghaiAt(today.minusDays(4), 19, 0),
                null, null, null, null,
                "DRAFT", List.of(
                        new DemoSection("chiefComplaint", "病例特点",
                                "中年男性，急性起病，发作性胸痛 1 天，心肌酶升高，心电图提示 ST-T 改变。"),
                        new DemoSection("diagnosis", "初步诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "抗血小板、抗凝、调脂稳定斑块，动态复查心肌酶及心电图，请心内科评估介入指征。")
                ), now
        );
        EmrRef round = upsertEmrRecord(
                e3, 10004L, 1303, "EMR-DEMO-INP-10004-ROUND", "DAILY_COURSE", "TPL_FIRST_COURSE",
                "日常病程记录", today.minusDays(2), 1,
                "DRAFT", "RESIDENT_DRAFT", "OVERDUE",
                "日常24小时内完成", DemoSeedSqlSupport.shanghaiAt(today.minusDays(2), 15, 0).plusHours(24),
                null, null, null, null,
                "DRAFT", List.of(
                        new DemoSection("chiefComplaint", "病情变化",
                                "患者胸痛较前缓解，夜间偶有胸闷，无呼吸困难。"),
                        new DemoSection("diagnosis", "目前诊断", "急性心肌梗死（待修正）"),
                        new DemoSection("treatmentPlan", "处理计划",
                                "继续抗血小板及调脂治疗，监测心电图及心肌酶变化。")
                ), now
        );
        // 仍在院（计划明日出院）：出院小结只能是草稿，不能已签署/已归档
        upsertEmrRecord(
                e3, 10004L, 1304, "EMR-DEMO-INP-10004-ARCH", "DISCHARGE", "TPL_DISCHARGE",
                "出院小结（草稿·计划明日出院）", today.minusDays(1), 1,
                "DRAFT", "RESIDENT_DRAFT", "ON_TIME",
                "出院小结 24 小时内完成", DemoSeedSqlSupport.shanghaiAt(today.plusDays(1), 10, 0).plusHours(24),
                null, null, null, null,
                "DRAFT", List.of(
                        new DemoSection("chiefComplaint", "入院情况",
                                "患者因发作性胸痛 1 天入院，诊断为非ST段抬高型急性冠脉综合征。"),
                        new DemoSection("diagnosis", "出院诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "出院医嘱",
                                "规律双联抗血小板及他汀治疗，1 周后心内科门诊复诊。")
                ), now
        );
        upsertEmrRecord(
                e3, 10004L, 1305, "EMR-DEMO-INP-10004-RET", "WARD_ROUND", "TPL_FIRST_COURSE",
                "查房记录", today.minusDays(3), 1,
                "DRAFT", "RETURNED_QC", "ON_TIME",
                "查房记录 24 小时内完成", null,
                "诊断依据不充分，请补充心电图与心肌酶结果",
                null, null, null,
                "DRAFT", List.of(
                        new DemoSection("chiefComplaint", "查房病情",
                                "患者今日诉胸痛明显缓解，生命体征平稳。"),
                        new DemoSection("diagnosis", "目前诊断", "非ST段抬高型急性冠脉综合征"),
                        new DemoSection("treatmentPlan", "处理计划",
                                "继续当前治疗方案，择期行冠脉评估。"),
                        new DemoSection("auxiliaryExam", "辅助检查与诊断依据", "")
                ), now
        );

        upsertConflict(round.recordId(), round.versionId(), "diagnosis",
                "急性心肌梗死", "检验/历史病历", "非ST段抬高型急性冠脉综合征",
                "修正诊断为非ST段抬高型急性冠脉综合征", now);
        // 清理旧种子遗留的归档行（出院小结已改草稿，归档样本不再成立）
        support.jdbc.update("DELETE FROM emr_archive WHERE archive_no = ?", "ARC-DEMO-10004-1");
    }

    void seedCopdEmrSamples(LocalDate today, LocalDateTime now) {
        Long e2 = support.seedEncounterId(2, "IP-DEMO-002");
        if (e2 == null) {
            return;
        }
        upsertEmrRecord(
                e2, 10005L, 1401, "EMR-DEMO-INP-10005-ADM", "ADMISSION", "TPL_ADMISSION",
                "入院记录（COPD急性加重）", today.minusDays(1), 1,
                "SIGNED", "SIGNED", "ON_TIME",
                "入院24小时内完成", DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 9, 0).plusHours(24),
                null, now.minusDays(1), DemoSeedSqlSupport.DEMO_DOCTOR_ID, null,
                "SIGNED", List.of(
                        new DemoSection("chiefComplaint", "主诉", "咳嗽、咳痰伴气促加重 3 天。"),
                        new DemoSection("presentIllness", "现病史",
                                "患者 3 天前受凉后咳嗽、咳黄痰，伴活动后气促明显加重，夜间不能平卧，无胸痛及咯血。"),
                        new DemoSection("pastHistory", "既往史",
                                "慢性阻塞性肺疾病病史 4 年，既往有青霉素过敏史；否认高血压、糖尿病。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 37.8℃，脉搏 96 次/分，呼吸 24 次/分，血压 142/86 mmHg，SpO2 92%（鼻导管吸氧 2L/min），双肺呼吸音粗，可闻及散在哮鸣音。"),
                        new DemoSection("diagnosis", "初步诊断", "慢性阻塞性肺疾病急性加重（J44.1）"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "予吸入支气管舒张剂、控制性氧疗，完善血气分析、血常规、胸部影像及电解质检查。")
                ), now
        );
        upsertEmrRecord(
                e2, 10005L, 1402, "EMR-DEMO-INP-10005-ROUND", "DAILY_COURSE", "TPL_FIRST_COURSE",
                "日常病程记录（入院第2天）", today, 1,
                "SIGNED", "SIGNED", "ON_TIME",
                "日常24小时内完成", now.plusHours(8),
                null, now, DemoSeedSqlSupport.DEMO_DOCTOR_ID, null,
                "SIGNED", List.of(
                        new DemoSection("chiefComplaint", "病情变化",
                                "患者气促较入院时减轻，咳嗽、咳痰减少，夜间可平卧。"),
                        new DemoSection("physicalExam", "体格检查",
                                "体温 37.3℃，脉搏 88 次/分，呼吸 20 次/分，血压 132/80 mmHg，SpO2 95%（鼻导管吸氧 2L/min），双肺呼吸音粗，哮鸣音较前减少。"),
                        new DemoSection("diagnosis", "目前诊断", "慢性阻塞性肺疾病急性加重（J44.1）"),
                        new DemoSection("treatmentPlan", "诊疗计划",
                                "继续吸入支气管舒张剂及控制性氧疗，复查血钾 6.8 mmol/L 报危急值，待复核并请上级医师评估。")
                ), now
        );
    }

    private static LocalDateTime seedRecordCreatedAt(String recordType, LocalDate recordDate, LocalDateTime now) {
        int hour = switch (recordType == null ? "" : recordType) {
            case "ADMISSION" -> 9;
            case "FIRST_COURSE" -> 11;
            case "WARD_ROUND", "DAILY_COURSE" -> 15;
            case "DISCHARGE", "SUMMARY" -> 16;
            default -> 10;
        };
        LocalDateTime createdAt = DemoSeedSqlSupport.shanghaiAt(recordDate, hour, 0);
        if (createdAt.isAfter(now)) {
            createdAt = now.minusMinutes(Math.max(0, 16 - hour) * 10L);
        }
        return createdAt;
    }

    private EmrRef upsertEmrRecord(
            long encounterId,
            long patientId,
            int sequence,
            String legacyRecordNo,
            String recordType,
            String templateCode,
            String title,
            LocalDate recordDate,
            int recordSeq,
            String status,
            String reviewStage,
            String qcStatus,
            String dueRule,
            LocalDateTime dueAt,
            String qcReturnReason,
            LocalDateTime signedAt,
            Long signedBy,
            LocalDateTime archivedAt,
            String versionStatus,
            List<DemoSection> contentSections,
            LocalDateTime now
    ) {
        long templateId = support.queryLong("SELECT id FROM emr_template WHERE code = ? ORDER BY id DESC LIMIT 1", templateCode);
        String templateVersion = support.queryString(
                "SELECT template_version FROM emr_template WHERE code = ? ORDER BY id DESC LIMIT 1",
                templateCode
        );
        if (templateVersion == null || templateVersion.isBlank()) {
            templateVersion = "1.0";
        }
        ObjectNode content = support.objectMapper.createObjectNode();
        ArrayNode sections = content.putArray("sections");
        StringBuilder plainBuilder = new StringBuilder();
        for (DemoSection section : contentSections) {
            sections.addObject()
                    .put("code", section.code())
                    .put("title", section.title())
                    .put("content", section.content());
            if (!plainBuilder.isEmpty()) {
                plainBuilder.append('\n');
            }
            plainBuilder.append(section.title()).append("：").append(section.content());
        }
        String contentJson = ConfigJson.write(support.objectMapper, content);
        String plainText = plainBuilder.toString();
        String contentHash = DemoSeedSqlSupport.sha256Hex(contentJson);

        LocalDateTime seedCreatedAt = seedRecordCreatedAt(recordType, recordDate, now);
        Map<String, Object> recordValues = DemoSeedSqlSupport.row(
                "record_no", DemoSeedNumbers.emrNo(recordDate, sequence),
                "encounter_id", encounterId,
                "patient_id", patientId,
                "emr_category", "INPATIENT",
                "registration_id", null,
                "record_type", recordType,
                "title", title,
                "record_date", recordDate,
                "record_seq", recordSeq,
                "template_id", templateId,
                "template_version", templateVersion,
                "author_doctor_id", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "department_id", DemoSeedSqlSupport.DEMO_DEPT_ID,
                "status", status,
                "creation_source", "MANUAL",
                "signed_at", signedAt,
                "signed_by", signedBy,
                "archived_at", archivedAt,
                "void_reason", null,
                "review_stage", reviewStage,
                "due_rule", dueRule,
                "due_at", dueAt,
                "qc_status", qcStatus,
                "qc_return_reason", qcReturnReason,
                "created_by", 90003L,
                "created_at", seedCreatedAt,
                "updated_by", 90003L,
                "updated_at", now,
                "version", 0
        );
        long recordId = support.upsertBySeedNumber("emr_record", "record_no", "EMR", sequence, legacyRecordNo, recordValues);

        Map<String, Object> versionValues = DemoSeedSqlSupport.row(
                "record_id", recordId,
                "version_no", 1,
                "content_json", contentJson,
                "plain_text", plainText,
                "content_hash", contentHash,
                "source", "MANUAL",
                "change_reason", null,
                "ai_generation_id", null,
                "based_on_version_id", null,
                "version_status", versionStatus,
                "diff_segments_json", null,
                "created_by", 90003L,
                "created_at", seedCreatedAt
        );
        long versionId = support.upsert("emr_record_version",
                "record_id = ? AND version_no = ?",
                new Object[]{recordId, 1}, versionValues);
        support.jdbc.update("UPDATE emr_record SET current_version_id = ?, updated_at = ? WHERE id = ?", versionId, now, recordId);
        seedSignatureIfSigned(recordId, versionId, contentHash, status, signedAt, signedBy, seedCreatedAt);
        return new EmrRef(recordId, versionId, contentHash);
    }

    private void seedSignatureIfSigned(
            long recordId, long versionId, String contentHash,
            String status, LocalDateTime signedAt, Long signedBy, LocalDateTime seedCreatedAt
    ) {
        boolean signed = ("SIGNED".equals(status) || "ARCHIVED".equals(status))
                && signedAt != null && signedBy != null;
        if (!signed) {
            support.jdbc.update("DELETE FROM emr_signature WHERE record_id = ? AND version_id = ?", recordId, versionId);
            return;
        }
        LocalDateTime effectiveSignedAt = signedAt.isBefore(seedCreatedAt)
                ? seedCreatedAt.plusMinutes(30) : signedAt;
        support.upsert("emr_signature",
                "version_id = ? AND signer_id = ? AND signer_role = ?",
                new Object[]{versionId, signedBy, "RESIDENT"},
                DemoSeedSqlSupport.row(
                        "record_id", recordId,
                        "version_id", versionId,
                        "signer_id", signedBy,
                        "signer_role", "RESIDENT",
                        "signer_name", "王建军",
                        "signed_at", effectiveSignedAt,
                        "content_hash", contentHash,
                        "signature_value", DemoSeedSqlSupport.sha256Hex(contentHash + "\n" + signedBy + "\n" + effectiveSignedAt),
                        "algorithm", "SHA-256",
                        "certificate_ref", null,
                        "ip", null,
                        "user_agent", null,
                        "attestation", "医生已确认病历内容并完成签名",
                        "status", "VALID",
                        "created_by", 90003L,
                        "created_at", effectiveSignedAt
                ));
    }

    private void upsertConflict(
            long recordId,
            long versionId,
            String sectionCode,
            String wrongText,
            String sourceLabel,
            String actualFact,
            String suggestedFix,
            LocalDateTime now
    ) {
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "record_id", recordId,
                "version_id", versionId,
                "section_code", sectionCode,
                "wrong_text", wrongText,
                "source_label", sourceLabel,
                "actual_fact", actualFact,
                "suggested_fix", suggestedFix,
                "resolved", 0,
                "resolved_by", null,
                "resolved_at", null,
                "created_at", now
        );
        support.upsert("emr_conflict",
                "record_id = ? AND section_code = ? AND wrong_text = ?",
                new Object[]{recordId, sectionCode, wrongText}, values);
    }

    private void upsertArchive(
            String archiveNo,
            long recordId,
            long versionId,
            String contentHash,
            LocalDateTime archivedAt,
            LocalDateTime now
    ) {
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "archive_no", archiveNo,
                "record_id", recordId,
                "version_id", versionId,
                "archive_type", "JSON",
                "content_hash", contentHash,
                "storage_uri", null,
                "file_id", null,
                "archive_scope", "SINGLE",
                "status", "ACTIVE",
                "archived_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "archived_at", archivedAt,
                "tool_call_id", null,
                "superseded_by_archive_id", null,
                "qc_revision_notice", 0,
                "created_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "created_at", now,
                "updated_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        support.upsert("emr_archive", "archive_no = ?", new Object[]{archiveNo}, values);
    }

    void seedConfigAndRag(long wardId, LocalDateTime now) {
        String layoutJson = "{\"scale\":1,\"rooms\":[{\"roomNo\":\"501\",\"x\":60,\"y\":60,\"w\":200,\"h\":120},"
                + "{\"roomNo\":\"502\",\"x\":300,\"y\":60,\"w\":220,\"h\":140}]}";
        support.upsert("ward_floor_layout",
                "ward_id = ? AND floor_code = ? AND layout_version = ?",
                new Object[]{wardId, "5F", 1},
                DemoSeedSqlSupport.row(
                        "ward_id", wardId,
                        "floor_code", "5F",
                        "layout_version", 1,
                        "layout_json", layoutJson,
                        "is_active", 1,
                        "updated_by", DemoSeedSqlSupport.DEMO_ADMIN_USER_ID,
                        "created_at", now,
                        "updated_at", now
                ));

        long zone1 = support.upsert("nurse_zone", "ward_id = ? AND zone_code = ?",
                new Object[]{wardId, "Z01"},
                DemoSeedSqlSupport.row(
                        "ward_id", wardId,
                        "zone_code", "Z01",
                        "zone_name", "一病区责任组",
                        "primary_nurse_id", DemoSeedSqlSupport.DEMO_NURSE_ID,
                        "primary_nurse_name", "吴秀英",
                        "allow_solo_high_risk", 0,
                        "status", "ACTIVE",
                        "created_at", now,
                        "updated_at", now
                ));
        long zone2 = support.upsert("nurse_zone", "ward_id = ? AND zone_code = ?",
                new Object[]{wardId, "Z02"},
                DemoSeedSqlSupport.row(
                        "ward_id", wardId,
                        "zone_code", "Z02",
                        "zone_name", "二病区责任组",
                        "primary_nurse_id", 4011L,
                        "primary_nurse_name", "周丽娟",
                        "allow_solo_high_risk", 1,
                        "status", "ACTIVE",
                        "created_at", now,
                        "updated_at", now
                ));
        upsertZoneRoom(zone1, wardId, "501");
        upsertZoneRoom(zone1, wardId, "502");
        upsertZoneRoom(zone1, wardId, "503");
        upsertZoneRoom(zone2, wardId, "504");
        upsertZoneRoom(zone2, wardId, "505");

        upsertRagDoc(
                "GUIDE-CAP-2026", "社区获得性肺炎抗感染诊疗指南", "GUIDELINE", "2026.1",
                "社区获得性肺炎经验性抗感染治疗、疗效评估与抗菌药物合理使用要点。",
                "1001,1002", "[\"J18.9\"]", "[\"抗感染\",\"过敏\"]", new BigDecimal("0.95"),
                "1001", "guide_cap", 12, "ACTIVE", now
        );
        upsertRagDoc(
                "DRUG-KB-BETA-LACTAM", "β-内酰胺类抗菌药物皮试与过敏警示", "DRUG_KB", "2026.1",
                "β-内酰胺类抗菌药物用药前过敏史核对、皮试与交叉过敏风险提示。",
                "1001,1002", "[\"J18.9\"]", "[\"过敏\",\"皮试\",\"抗菌药物\"]", new BigDecimal("0.90"),
                "1001", "drug_kb_beta_lactam", 8, "ACTIVE", now
        );
        upsertRagDoc(
                "QC-RULE-EMR-TIMEOUT", "病历书写时效质控规则（草稿）", "QC_RULE", "1.0",
                "入院记录、首次病程记录、日常病程记录书写与签审时限质控规则（草稿）。",
                "1001,1002", "[]", "[\"质控\",\"超时\"]", new BigDecimal("0.85"),
                "1001", "qc_rule_emr_timeout", 4, "DRAFT", now
        );

        upsertRagSkill(
                "SKILL-EMR-ROUTING", "病历生成知识路由", "按病历生成场景路由到指南类知识文档，辅助生成结构化病历草稿。",
                "[\"肺炎\",\"入院记录\",\"病程记录\"]",
                "{\"scenes\":[\"EMR_GENERATION\"],\"sourceTypes\":[\"GUIDELINE\"]}",
                5, new BigDecimal("0.65"), "ACTIVE", now
        );
        upsertRagSkill(
                "SKILL-ORDER-REVIEW", "医嘱预审知识路由", "按医嘱预审场景路由到药品知识库与指南，提示过敏及相互作用风险。",
                "[\"医嘱\",\"用药\",\"过敏\"]",
                "{\"scenes\":[\"ORDER_REVIEW\"],\"sourceTypes\":[\"DRUG_KB\",\"GUIDELINE\"]}",
                5, new BigDecimal("0.60"), "ACTIVE", now
        );
        upsertRagSkill(
                "SKILL-PATHWAY-LEGACY", "旧版路径推荐路由（已停用）", "历史临床路径推荐路由配置，保留用于配置页停用状态展示。",
                "[\"路径\",\"推荐\"]",
                "{\"scenes\":[\"PATHWAY_REVIEW\"],\"sourceTypes\":[\"GUIDELINE\"]}",
                3, new BigDecimal("0.50"), "DISABLED", now
        );
    }

    private void upsertZoneRoom(long zoneId, long wardId, String roomNo) {
        Long roomId = support.queryId(
                "SELECT id FROM room WHERE ward_id = ? AND room_no = ? ORDER BY id LIMIT 1",
                wardId, roomNo
        );
        if (roomId == null) {
            return;
        }
        support.upsert("nurse_zone_room", "zone_id = ? AND room_id = ?",
                new Object[]{zoneId, roomId},
                DemoSeedSqlSupport.row("zone_id", zoneId, "room_id", roomId, "room_no", roomNo));
    }

    private void upsertRagDoc(
            String docCode,
            String title,
            String sourceType,
            String version,
            String abstractText,
            String departmentScope,
            String icdCodesJson,
            String riskTagsJson,
            BigDecimal authorityScore,
            String ownerDept,
            String chromaCollection,
            int chunkCount,
            String status,
            LocalDateTime now
    ) {
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "doc_code", docCode,
                "doc_title", title,
                "source_type", sourceType,
                "version", version,
                "abstract_text", abstractText,
                "department_scope", departmentScope,
                "icd_codes_json", icdCodesJson,
                "risk_tags_json", riskTagsJson,
                "authority_score", authorityScore,
                "owner_dept", ownerDept,
                "storage_uri", null,
                "file_id", null,
                "chroma_collection", chromaCollection,
                "chunk_count", chunkCount,
                "status", status,
                "uploaded_by", DemoSeedSqlSupport.DEMO_ADMIN_USER_ID,
                "maintained_by", DemoSeedSqlSupport.DEMO_ADMIN_USER_ID,
                "created_at", now,
                "updated_at", now
        );
        support.upsert("rag_knowledge_doc", "(doc_code = ? OR doc_code = ?) AND version = ?",
                new Object[]{docCode, DemoSeedSqlSupport.legacyCodeOf(docCode), version}, values);
    }

    private void upsertRagSkill(
            String skillCode,
            String skillName,
            String abstractText,
            String triggerKeywordsJson,
            String ragScopeJson,
            int topK,
            BigDecimal minScore,
            String status,
            LocalDateTime now
    ) {
        Map<String, Object> values = DemoSeedSqlSupport.row(
                "skill_code", skillCode,
                "skill_name", skillName,
                "abstract_text", abstractText,
                "trigger_keywords_json", triggerKeywordsJson,
                "rag_scope_json", ragScopeJson,
                "top_k", topK,
                "min_score", minScore,
                "status", status,
                "maintained_by", DemoSeedSqlSupport.DEMO_ADMIN_USER_ID,
                "created_at", now,
                "updated_at", now
        );
        support.upsert("rag_skill", "skill_code = ? OR skill_code = ?",
                new Object[]{skillCode, DemoSeedSqlSupport.legacyCodeOf(skillCode)}, values);
    }

    void seedOutpatientExtras(LocalDate today, LocalDateTime now) {
        LocalDateTime visitDay = DemoSeedSqlSupport.shanghaiAt(today.minusDays(3), 9, 0);
        // 历史处方挂历史挂号 59004（3 天前已就诊，StubOutpatientPort 同步登记），
        // 不再挂今日候诊的 60004，避免同一挂号号既 3 天前已发药又今天候诊。
        Map<String, Object> rxValues = DemoSeedSqlSupport.row(
                "prescription_no", DemoSeedNumbers.no("CF", today.minusDays(3), 1001),
                "registration_id", 59004L,
                "patient_id", 10005L,
                "doctor_id", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "department_id", DemoSeedSqlSupport.DEMO_DEPT_ID,
                "diagnosis", "急性支气管炎",
                "exam_order_id", null,
                "previous_prescription_no", null,
                "pharmacy_status", "DISPENSED",
                "pay_order_no", DemoSeedNumbers.no("PAY", today.minusDays(3), 1002),
                "pay_status", "PAID",
                "payer_user_id", 10005L,
                "refund_no", null,
                "shortages", null,
                "check_in_time", visitDay,
                "call_time", visitDay.plusMinutes(10),
                "arrive_time", visitDay.plusMinutes(10),
                "review_result", "PASS",
                "review_remark", "审方通过，已发药",
                "return_reason", null,
                "pharmacist_id", 3006L,
                "dispensed_at", visitDay.plusMinutes(40),
                "created_at", visitDay.plusMinutes(20),
                "updated_at", now,
                "version", 0
        );
        long rxId = support.upsertBySeedNumber("prescription", "prescription_no", "CF", 1001,
                "CF-DEMO-60004-1", rxValues);
        support.upsert("prescription_item", "prescription_id = ? AND drug_id = ?",
                new Object[]{rxId, 5L},
                DemoSeedSqlSupport.row(
                        "prescription_id", rxId,
                        "drug_id", 5L,
                        "drug_name", "阿莫西林胶囊",
                        "drug_usage", "每次1粒，每日3次",
                        "drug_number", new BigDecimal("2"),
                        "drug_price", new BigDecimal("18.00"),
                        "amount", new BigDecimal("36.00")
                ));

        Map<String, Object> consultValues = DemoSeedSqlSupport.row(
                "consultation_no", DemoSeedNumbers.no("WZ", today, 1001),
                "emr_category", "OUTPATIENT",
                "encounter_id", null,
                "registration_id", 60004L,
                "patient_id", 10005L,
                "doctor_id", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "department_id", DemoSeedSqlSupport.DEMO_DEPT_ID,
                "chief_complaint", "咳嗽、喘息加重 2 天",
                "present_illness", "患者 2 天前受凉后咳嗽、喘息加重，夜间明显，活动后气促。",
                "past_history", "既往支气管哮喘病史 4 年，季节性发作；青霉素过敏。",
                "physical_exam", "体温 36.6℃，脉搏 88 次/分，血压 132/80 mmHg，双肺可闻及散在哮鸣音。",
                "initial_diagnosis", "支气管哮喘急性发作",
                "note", "建议完善肺功能检查，予解痉平喘及抗炎治疗。",
                "status", "SAVED",
                "emr_record_id", null,
                "ai_generation_id", null,
                "created_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "created_at", consultationDraftCreatedAt(today, now),
                "updated_by", DemoSeedSqlSupport.DEMO_DOCTOR_ID,
                "updated_at", now,
                "version", 0
        );
        support.upsertBySeedNumber("consultation_record", "consultation_no", "WZ", 1001,
                "WZ-DEMO-60004-1", consultValues);
    }

    private static LocalDateTime consultationDraftCreatedAt(LocalDate today, LocalDateTime now) {
        java.time.LocalTime shanghaiTime = now.atZone(ZoneOffset.UTC)
                .withZoneSameInstant(DemoSeedSqlSupport.SHANGHAI).toLocalTime();
        if (DemoSeedTimes.clinicOpen(shanghaiTime)) {
            return DemoSeedTimes.pastCapped(DemoSeedSqlSupport.shanghaiAt(today, 9, 15), now, 15);
        }
        if (shanghaiTime.isAfter(java.time.LocalTime.of(17, 30))) {
            return DemoSeedSqlSupport.shanghaiAt(today, 9, 15);
        }
        return DemoSeedSqlSupport.shanghaiAt(today.minusDays(1), 16, 30);
    }
}
