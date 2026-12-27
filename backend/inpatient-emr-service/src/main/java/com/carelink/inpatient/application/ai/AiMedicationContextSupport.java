package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.application.emr.EmrRedactor;
import com.carelink.inpatient.application.emr.EmrTexts.SectionView;
import com.carelink.inpatient.application.port.MedicationContextPort.DrugLine;
import com.carelink.inpatient.application.port.MedicationContextPort.ExamLine;
import com.carelink.inpatient.application.port.MedicationContextPort.InpatientMedicationOrderSnapshot;
import com.carelink.inpatient.application.port.MedicationContextPort.OrderDrugLine;
import com.carelink.inpatient.application.port.MedicationContextPort.OutpatientExamSnapshot;
import com.carelink.inpatient.application.port.MedicationContextPort.OutpatientPrescriptionSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 将门诊处方与住院有效用药医嘱脱敏后统一注入 AI 输入、上下文快照 manifest，并生成病历证据摘要。
 */
final class AiMedicationContextSupport {

    private AiMedicationContextSupport() {
    }

    record MedicationContextResult(List<MedicationEvidence> evidences, String summaryText) {
        static final MedicationContextResult EMPTY = new MedicationContextResult(List.of(), "");
    }

    record MedicationEvidence(Long sourceId, String summary, String sectionCode, String sourceType) {
        MedicationEvidence(Long sourceId, String summary) {
            this(sourceId, summary, "treatmentPlan", "ORDER");
        }
    }

    static MedicationContextResult appendOutpatientExams(
            ArrayNode inputExams,
            ObjectNode manifest,
            List<OutpatientExamSnapshot> exams,
            List<String> secrets
    ) {
        List<OutpatientExamSnapshot> examList = exams == null ? List.of() : exams;
        ArrayNode examManifest = manifest.putArray("exams");
        List<MedicationEvidence> evidences = new ArrayList<>();
        List<String> summaryParts = new ArrayList<>();
        for (OutpatientExamSnapshot order : examList) {
            List<String> lineTexts = new ArrayList<>();
            for (ExamLine line : order.items()) {
                String name = redact(line.itemName(), secrets);
                String result = redact(line.examResult(), secrets);
                if (name.isBlank()) {
                    continue;
                }
                ObjectNode inRow = inputExams.addObject();
                inRow.put("itemName", name);
                inRow.put("examType", line.examType());
                inRow.put("examState", line.examState());
                if (!result.isBlank()) {
                    inRow.put("examResult", result);
                }
                inRow.put("sourceLabel", "OUTPATIENT_EXAM");
                inRow.put("verified", !result.isBlank());
                ObjectNode mfRow = examManifest.addObject();
                mfRow.put("itemName", name);
                mfRow.put("examType", line.examType());
                mfRow.put("examState", line.examState());
                if (!result.isBlank()) {
                    mfRow.put("examResult", result);
                }
                lineTexts.add(result.isBlank() ? name + "（待出报告）" : name + "：" + result);
            }
            if (!lineTexts.isEmpty()) {
                String label = order.examOrderNo().isBlank() ? "门诊检查" : "门诊检查(" + order.examOrderNo() + ")";
                String joined = label + "：" + String.join("；", lineTexts);
                evidences.add(new MedicationEvidence(order.examOrderId(), joined, "auxiliaryExam", "EXAM_REPORT"));
                summaryParts.add(joined);
            }
        }
        if (summaryParts.isEmpty()) {
            return MedicationContextResult.EMPTY;
        }
        return new MedicationContextResult(List.copyOf(evidences), "本次检查检验：" + String.join("；", summaryParts) + "。");
    }

    static MedicationContextResult append(
            ObjectNode input,
            ObjectNode manifest,
            List<OutpatientPrescriptionSnapshot> prescriptions,
            List<InpatientMedicationOrderSnapshot> orders,
            List<String> secrets
    ) {
        List<OutpatientPrescriptionSnapshot> rxList = prescriptions == null ? List.of() : prescriptions;
        List<InpatientMedicationOrderSnapshot> orderList = orders == null ? List.of() : orders;
        ArrayNode rxInput = input.putArray("prescriptions");
        ArrayNode rxManifest = manifest.putArray("prescriptions");
        ArrayNode orderInput = input.putArray("activeOrders");
        ArrayNode orderManifest = manifest.putArray("activeOrders");

        List<MedicationEvidence> evidences = new ArrayList<>();
        List<String> summaryParts = new ArrayList<>();

        for (OutpatientPrescriptionSnapshot rx : rxList) {
            List<String> lineTexts = new ArrayList<>();
            ObjectNode inRow = rxInput.addObject();
            ObjectNode mfRow = rxManifest.addObject();
            writePrescriptionNode(inRow, rx, secrets, lineTexts);
            writePrescriptionNode(mfRow, rx, secrets, null);
            if (!lineTexts.isEmpty()) {
                String label = rx.prescriptionNo().isBlank() ? "门诊处方" : "门诊处方(" + rx.prescriptionNo() + ")";
                String joined = label + "：" + String.join("；", lineTexts);
                evidences.add(new MedicationEvidence(rx.prescriptionId(), joined));
                summaryParts.add(joined);
            }
        }

        for (InpatientMedicationOrderSnapshot order : orderList) {
            List<String> lineTexts = new ArrayList<>();
            ObjectNode inRow = orderInput.addObject();
            ObjectNode mfRow = orderManifest.addObject();
            writeOrderNode(inRow, order, secrets, lineTexts);
            writeOrderNode(mfRow, order, secrets, null);
            if (!lineTexts.isEmpty()) {
                String label = order.orderNo().isBlank() ? "住院用药医嘱" : "住院用药医嘱(" + order.orderNo() + ")";
                String joined = label + "：" + String.join("；", lineTexts);
                evidences.add(new MedicationEvidence(order.orderId(), joined));
                summaryParts.add(joined);
            }
        }

        if (summaryParts.isEmpty()) {
            return MedicationContextResult.EMPTY;
        }
        String summaryText = "当前有效处方/用药：" + String.join("；", summaryParts) + "。";
        return new MedicationContextResult(List.copyOf(evidences), summaryText);
    }

    private static void writePrescriptionNode(
            ObjectNode target,
            OutpatientPrescriptionSnapshot rx,
            List<String> secrets,
            List<String> lineCollector
    ) {
        if (rx.prescriptionId() != null) {
            target.put("prescriptionId", Long.toString(rx.prescriptionId()));
        }
        target.put("prescriptionNo", redact(rx.prescriptionNo(), secrets));
        target.put("diagnosis", redact(rx.diagnosis(), secrets));
        target.put("pharmacyStatus", rx.pharmacyStatus());
        ArrayNode items = target.putArray("items");
        for (DrugLine line : rx.items()) {
            String drugName = redact(line.drugName(), secrets);
            String usage = redact(line.usage(), secrets);
            String qty = redact(line.quantityText(), secrets);
            ObjectNode itemNode = items.addObject();
            itemNode.put("drugName", drugName);
            itemNode.put("usage", usage);
            itemNode.put("quantity", qty);
            if (lineCollector != null && !drugName.isBlank()) {
                StringBuilder sb = new StringBuilder(drugName);
                if (!usage.isBlank()) {
                    sb.append(" ").append(usage);
                }
                if (!qty.isBlank()) {
                    sb.append(" ×").append(qty);
                }
                lineCollector.add(sb.toString());
            }
        }
    }

    private static void writeOrderNode(
            ObjectNode target,
            InpatientMedicationOrderSnapshot order,
            List<String> secrets,
            List<String> lineCollector
    ) {
        if (order.orderId() != null) {
            target.put("orderId", Long.toString(order.orderId()));
        }
        target.put("orderNo", redact(order.orderNo(), secrets));
        target.put("orderType", order.orderType());
        target.put("status", order.status());
        ArrayNode items = target.putArray("items");
        for (OrderDrugLine line : order.items()) {
            String itemName = redact(line.itemName(), secrets);
            String dosage = redact(line.dosageText(), secrets);
            String route = line.routeCode();
            String freq = line.frequencyCode();
            ObjectNode itemNode = items.addObject();
            itemNode.put("itemName", itemName);
            itemNode.put("dosage", dosage);
            itemNode.put("routeCode", route);
            itemNode.put("frequencyCode", freq);
            if (line.durationDays() != null) {
                itemNode.put("durationDays", line.durationDays());
            }
            if (lineCollector != null && !itemName.isBlank()) {
                StringBuilder sb = new StringBuilder(itemName);
                if (!dosage.isBlank()) {
                    sb.append(" ").append(dosage);
                }
                if (!route.isBlank()) {
                    sb.append(" ").append(route);
                }
                if (!freq.isBlank()) {
                    sb.append(" ").append(freq);
                }
                if (line.durationDays() != null) {
                    sb.append(" ").append(line.durationDays()).append("天");
                }
                lineCollector.add(sb.toString());
            }
        }
    }

    private static String redact(String raw, List<String> secrets) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return EmrRedactor.redact(raw, secrets);
    }

    /**
     * 兜底确保本次真实检查检验与处方/用药事实落入对应病历章节，避免模板缺少 auxiliaryExam
     * 或大模型漏写/误写“未开立处方”导致检查结果与处方消失。
     */
    static List<SectionView> enrichSectionsWithFacts(
            List<SectionView> baseSections,
            String examSummary,
            String medSummary,
            JsonNode aiSections,
            List<String> secrets
    ) {
        List<SectionView> result = new ArrayList<>(baseSections == null ? List.of() : baseSections);
        String aiAux = aiSections != null && aiSections.path("auxiliaryExam").isValueNode()
                ? redact(aiSections.path("auxiliaryExam").asText("").trim(), secrets)
                : "";
        String factualExam = examSummary == null ? "" : examSummary.trim();
        String examContent = resolveExamSectionText(aiAux, factualExam);
        if (!examContent.isBlank()) {
            int auxIdx = indexOfCode(result, "auxiliaryExam");
            if (auxIdx >= 0) {
                SectionView current = result.get(auxIdx);
                String merged = current.content() == null || current.content().isBlank() || deniesExam(current.content())
                        ? examContent
                        : current.content();
                result.set(auxIdx, new SectionView(current.code(), current.title(), merged));
            } else {
                int insertIdx = insertIndexForAuxiliaryExam(result);
                result.add(insertIdx, new SectionView("auxiliaryExam", "辅助检查", examContent));
            }
        }
        String factualMed = medSummary == null ? "" : medSummary.trim();
        if (!factualMed.isBlank()) {
            int planIdx = indexOfCode(result, "treatmentPlan");
            if (planIdx >= 0) {
                SectionView current = result.get(planIdx);
                String text = current.content() == null ? "" : current.content().trim();
                String merged = mergeMedicationIntoPlan(text, factualMed);
                result.set(planIdx, new SectionView(current.code(), current.title(), merged));
            }
        }
        return List.copyOf(result);
    }

    private static String resolveExamSectionText(String aiAux, String factualExam) {
        if (factualExam.isBlank()) {
            return aiAux;
        }
        if (aiAux.isBlank() || deniesExam(aiAux)) {
            return factualExam;
        }
        return aiAux;
    }

    private static boolean deniesExam(String text) {
        return text.contains("未查") || text.contains("未见检查") || text.contains("无检查")
                || text.contains("未开立检查") || text.contains("暂无检查");
    }

    private static String mergeMedicationIntoPlan(String existingPlan, String factualMed) {
        if (existingPlan.isBlank()) {
            return factualMed;
        }
        if (existingPlan.contains("未开立处方") || existingPlan.contains("未开具处方") || existingPlan.contains("暂无处方")) {
            String cleaned = existingPlan
                    .replaceAll("[；;，,。\\s]*本次未开立处方[^。；;]*[。；;]?", "")
                    .replaceAll("[；;，,。\\s]*未开立处方[^。；;]*[。；;]?", "")
                    .replaceAll("[；;，,。\\s]*未开具处方[^。；;]*[。；;]?", "")
                    .trim();
            return cleaned.isBlank() ? factualMed : cleaned + "；" + factualMed;
        }
        if (existingPlan.contains("处方") || existingPlan.contains("医嘱")) {
            return existingPlan;
        }
        return existingPlan + "\n" + factualMed;
    }

    private static int indexOfCode(List<SectionView> sections, String code) {
        for (int i = 0; i < sections.size(); i++) {
            if (code.equals(sections.get(i).code())) {
                return i;
            }
        }
        return -1;
    }

    private static int insertIndexForAuxiliaryExam(List<SectionView> sections) {
        int physicalIdx = indexOfCode(sections, "physicalExam");
        if (physicalIdx >= 0) {
            return physicalIdx + 1;
        }
        int diagIdx = indexOfCode(sections, "diagnosis");
        if (diagIdx >= 0) {
            return diagIdx;
        }
        int initDiagIdx = indexOfCode(sections, "initialDiagnosis");
        if (initDiagIdx >= 0) {
            return initDiagIdx;
        }
        return sections.size();
    }
}
