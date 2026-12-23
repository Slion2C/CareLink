package com.carelink.inpatient.application.consultation;

import com.carelink.inpatient.domain.exception.DomainExceptions;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 生命体征合理范围硬规则（与前端 physicalExam.ts 同一套口径）。
 * 只拦截生理上不可能/明显录入错误的值；超出参考范围但可能的病情数值（如发热、高血压）不拦截。
 */
final class VitalSignsRules {

    private VitalSignsRules() {
    }

    private record Range(String label, String unit, Pattern pattern, double min, double max) {
    }

    private static final Range[] RANGES = {
            new Range("体温", "℃", Pattern.compile("(?:体温|T)\\s*[:：]?\\s*(-?\\d+(?:\\.\\d+)?)\\s*(?:℃|°C)?"), 30, 45),
            new Range("脉搏", "次/分", Pattern.compile("(?:脉搏|心率|HR)\\s*[:：]?\\s*(\\d+)\\s*(?:次/分|bpm)?"), 20, 250),
            new Range("呼吸", "次/分", Pattern.compile("(?:呼吸|RR)\\s*[:：]?\\s*(\\d+)\\s*(?:次/分)?"), 5, 60),
            new Range("SpO₂", "%", Pattern.compile("(?:SpO[₂2]|血氧(?:饱和度)?)\\s*[:：]?\\s*(\\d{2,3})\\s*%?"), 50, 100),
            new Range("疼痛评分", "/10", Pattern.compile("(?:疼痛评分|疼痛)\\s*[:：]?\\s*(\\d{1,2})\\s*(?:/\\s*10)?"), 0, 10),
    };

    private static final Pattern BLOOD_PRESSURE =
            Pattern.compile("(?:血压|BP)\\s*[:：]?\\s*(\\d{2,3})\\s*/\\s*(\\d{2,3})\\s*(?:mmHg)?");

    static void requirePlausible(String physicalExam) {
        if (physicalExam == null || physicalExam.isBlank()) {
            return;
        }
        for (Range range : RANGES) {
            Matcher matcher = range.pattern().matcher(physicalExam);
            if (!matcher.find()) {
                continue;
            }
            double value = Double.parseDouble(matcher.group(1));
            if (value < range.min() || value > range.max()) {
                throw new DomainExceptions.ValidationException(
                        range.label() + " " + matcher.group(1) + range.unit()
                                + " 超出合理范围（" + trim(range.min()) + "–" + trim(range.max()) + range.unit() + "），请核对录入");
            }
        }
        Matcher bp = BLOOD_PRESSURE.matcher(physicalExam);
        if (bp.find()) {
            int systolic = Integer.parseInt(bp.group(1));
            int diastolic = Integer.parseInt(bp.group(2));
            if (systolic < 50 || systolic > 300) {
                throw new DomainExceptions.ValidationException("收缩压 " + systolic + "mmHg 超出合理范围（50–300mmHg），请核对录入");
            }
            if (diastolic < 30 || diastolic > 200) {
                throw new DomainExceptions.ValidationException("舒张压 " + diastolic + "mmHg 超出合理范围（30–200mmHg），请核对录入");
            }
            if (systolic <= diastolic) {
                throw new DomainExceptions.ValidationException("收缩压应高于舒张压，请核对血压录入");
            }
        }
    }

    private static String trim(double value) {
        return value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
    }
}
