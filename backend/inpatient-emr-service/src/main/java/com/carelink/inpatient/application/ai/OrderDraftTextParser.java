package com.carelink.inpatient.application.ai;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一段话批量开医嘱的规则解析（Phase 5）：只产出草稿字段，不落库、不开正式医嘱。
 * 医生确认后由 DoctorIntentService 落 DRAFT，再走现有提交校对拆解
 * （OrderCommandService.verify → OrderFrequencyPlanner）。
 * 支持「输液 Q8H 5天」「输液5天」类长期医嘱：频次码与疗程天数一并解析。
 */
public final class OrderDraftTextParser {

    /** 与 OrderFrequencyPlanner 允许频次一致；AI 给出的非法频次在落草稿前剔除。 */
    public static final Set<String> FREQUENCY_CODES = Set.of(
            "QD", "DAILY", "BID", "TID", "QOD", "Q4H", "Q6H", "Q8H", "Q12H", "QN");

    private static final Pattern DURATION_ARABIC = Pattern.compile("(\\d{1,3})\\s*天");
    private static final Pattern DURATION_CHINESE = Pattern.compile("([一二两三四五六七八九十]{1,3})\\s*天");
    private static final Pattern DRUG = Pattern.compile("开立(.+?)(?:临时医嘱|长期医嘱|医嘱|$)");
    /** 途径词（长词优先）：作前缀时须从项目名剥离，否则「口服阿司匹林」匹配不到价格目录。 */
    private static final String ROUTE_WORDS =
            "静脉滴注|静脉注射|肌肉注射|皮下注射|雾化吸入|静滴|静推|口服|肌注|皮下|雾化|输液|滴注";
    private static final Pattern ROUTE_PREFIX = Pattern.compile("^(" + ROUTE_WORDS + ")");
    private static final Pattern ROUTE_SUFFIX = Pattern.compile("(" + ROUTE_WORDS + ")$");
    /** 检查/处置动词前缀（长词优先）：「复查尿常规」「查血常规」「做心电图」的动词不是项目名，
     *  不剥离则目录匹配不到（零价）且与「尿常规」去重判异、重复拆两条。 */
    private static final Pattern VERB_PREFIX = Pattern.compile(
            "^(请|麻烦)?(复查|检查|检验|开立|给予|加用|使用|查|做|测|行)");
    /** 剥离后只剩这类泛称说明途径词本身就是项目名（如「雾化吸入治疗」「输液」），不剥离。 */
    private static final Set<String> GENERIC_REMAINDERS = Set.of("治疗", "注射", "滴注", "吸入", "给药");
    /** 剂量规格尾巴，如 100mg / 0.5g / 10ml；浓度（0.9%氯化钠）不算剂量，不剥离。 */
    private static final Pattern DOSAGE_TOKEN =
            Pattern.compile("(?i)\\d+(?:\\.\\d+)?\\s*(?:mg|μg|ug|g|ml|iu|单位|片|粒|支|瓶|袋)");

    private OrderDraftTextParser() {
    }

    public record ParsedDraft(
            String itemName,
            String orderType,
            String itemType,
            String routeCode,
            String frequencyCode,
            Integer durationDays
    ) {
    }

    /** 该片段是否像一条医嘱（批量解析的入选门槛）。 */
    public static boolean looksLikeOrder(String segment) {
        return segment.contains("医嘱") || segment.contains("开立") || segment.contains("给予")
                || segment.contains("口服") || segment.contains("静脉") || segment.contains("肌注")
                || segment.contains("雾化") || segment.contains("检查") || segment.contains("复查")
                || segment.contains("输液") || segment.contains("静滴") || segment.contains("滴注")
                || segment.contains("皮下") || segment.contains("注射");
    }

    public static ParsedDraft parse(String segment) {
        String frequency = frequencyOf(segment);
        Integer durationDays = durationDaysOf(segment);
        String orderType;
        if (segment.contains("备用")) {
            orderType = "PRN";
        } else if (segment.contains("临时")) {
            orderType = "STAT";
        } else if (segment.contains("长期") || durationDays != null || isRecurringFrequency(frequency)) {
            // 带疗程天数或小时/每晚频次的必然是长期医嘱，如「输液 Q8H 5天」「输液5天」。
            orderType = "LONG";
        } else {
            orderType = "STAT";
        }
        return new ParsedDraft(
                itemNameOf(segment),
                orderType,
                segment.contains("检查") || segment.contains("复查") ? "EXAM" : "DRUG",
                routeCodeOf(segment),
                frequency,
                durationDays
        );
    }

    public static String frequencyOf(String segment) {
        String upper = segment.toUpperCase(Locale.ROOT);
        // 小时频次先于 QD 等短码匹配，避免子串误判。
        if (upper.contains("Q4H") || segment.contains("每4小时") || segment.contains("每四小时")) return "Q4H";
        if (upper.contains("Q6H") || segment.contains("每6小时") || segment.contains("每六小时")) return "Q6H";
        if (upper.contains("Q8H") || segment.contains("每8小时") || segment.contains("每八小时")) return "Q8H";
        if (upper.contains("Q12H") || segment.contains("每12小时") || segment.contains("每十二小时")) return "Q12H";
        if (upper.contains("QOD") || segment.contains("隔日")) return "QOD";
        if (upper.contains("QN") || segment.contains("每晚") || segment.contains("睡前")) return "QN";
        if (upper.contains("BID") || segment.contains("每日两次") || segment.contains("一日两次")) return "BID";
        if (upper.contains("TID") || segment.contains("每日三次") || segment.contains("一日三次")) return "TID";
        if (upper.contains("QD") || segment.contains("每日一次") || segment.contains("一日一次")) return "QD";
        return "";
    }

    /** 疗程天数：阿拉伯数字或中文数字 + 天；超出 1~30 返回 null（草稿留空由医生补）。 */
    public static Integer durationDaysOf(String segment) {
        Matcher arabic = DURATION_ARABIC.matcher(segment);
        if (arabic.find()) {
            return validDays(Integer.parseInt(arabic.group(1)));
        }
        Matcher chinese = DURATION_CHINESE.matcher(segment);
        if (chinese.find()) {
            return validDays(chineseNumber(chinese.group(1)));
        }
        return null;
    }

    /** AI/覆盖参数里的频次校验：合法返回大写码，否则返回空串。 */
    public static String validFrequency(Object raw) {
        if (raw == null) {
            return "";
        }
        String code = String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        return FREQUENCY_CODES.contains(code) ? code : "";
    }

    /** AI/覆盖参数里的疗程校验：1~30 的整数，否则 null。 */
    public static Integer validDurationDays(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return validDays((int) Math.round(Double.parseDouble(String.valueOf(raw).trim())));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean isRecurringFrequency(String frequency) {
        return switch (frequency) {
            case "Q4H", "Q6H", "Q8H", "Q12H", "QN", "QOD" -> true;
            default -> false;
        };
    }

    private static Integer validDays(int days) {
        return days >= 1 && days <= 30 ? days : null;
    }

    private static int chineseNumber(String text) {
        int[] digits = new int[text.length()];
        for (int i = 0; i < text.length(); i++) {
            digits[i] = switch (text.charAt(i)) {
                case '一' -> 1;
                case '二', '两' -> 2;
                case '三' -> 3;
                case '四' -> 4;
                case '五' -> 5;
                case '六' -> 6;
                case '七' -> 7;
                case '八' -> 8;
                case '九' -> 9;
                case '十' -> 10;
                default -> 0;
            };
        }
        if (digits.length == 1) {
            return digits[0];
        }
        if (digits.length == 2) {
            // 十五 / 二十
            return digits[0] == 10 ? 10 + digits[1] : digits[0] * 10;
        }
        // 二十五
        return digits[0] * 10 + digits[2];
    }

    /** 从原文/项目名识别途径码；识别不到返回空串。途径词从项目名剥离后仍靠此填充 routeCode。 */
    public static String routeCodeOf(String segment) {
        if (segment == null) return "";
        if (segment.contains("口服")) return "PO";
        if (segment.contains("静脉滴注") || segment.contains("静滴") || segment.contains("输液")
                || segment.contains("滴注")) return "IVGTT";
        if (segment.contains("静脉注射") || segment.contains("静推")) return "IVP";
        if (segment.contains("肌肉注射") || segment.contains("肌注")) return "IM";
        if (segment.contains("皮下")) return "SC";
        if (segment.contains("雾化")) return "INH";
        return "";
    }

    /**
     * 剥离项目名开头的途径前缀（可叠加，如「给予口服…」已在外层去动词）：
     * 「口服阿司匹林」→「阿司匹林」、「静滴头孢曲松」→「头孢曲松」。
     * 剥离后为空或只剩泛称（「输液」「雾化吸入治疗」）时保留原名，避免把项目名剥没。
     */
    public static String stripRoutePrefix(String itemName) {
        if (itemName == null) {
            return "";
        }
        String name = itemName.trim();
        while (true) {
            Matcher matcher = ROUTE_PREFIX.matcher(name);
            if (!matcher.find()) {
                return name;
            }
            String remainder = name.substring(matcher.end()).trim();
            if (remainder.length() < 2 || GENERIC_REMAINDERS.contains(remainder)) {
                return name;
            }
            name = remainder;
        }
    }

    /**
     * 剥离项目名开头的动词前缀（可与途径词叠加，如「复查尿常规」→「尿常规」、
     * 「查血常规」→「血常规」、「做心电图」→「心电图」）。剥离后不足 2 字保留原名，
     * 避免把「检查」这类本身即泛称的项目名剥没。
     */
    public static String stripVerbPrefix(String itemName) {
        if (itemName == null) {
            return "";
        }
        String name = itemName.trim();
        while (true) {
            Matcher matcher = VERB_PREFIX.matcher(name);
            if (!matcher.find()) {
                return name;
            }
            String remainder = name.substring(matcher.end()).trim();
            if (remainder.length() < 2) {
                return name;
            }
            name = remainder;
        }
    }

    /** 项目名清洗：动词前缀与途径前缀交替剥离（「复查口服…」类叠加写法）。 */
    public static String stripActionPrefixes(String itemName) {
        if (itemName == null) {
            return "";
        }
        String name = itemName.trim();
        for (int i = 0; i < 4; i++) {
            String stripped = stripRoutePrefix(stripVerbPrefix(name));
            if (stripped.equals(name)) {
                return name;
            }
            name = stripped;
        }
        return name;
    }

    /**
     * 去重用的规范化项目名：剥动词/途径前缀/后缀、去剂量规格尾巴、去空白标点、转小写。
     * 「口服阿司匹林100mg」「阿司匹林」规范化后相同；剂量差异由 {@link #dosageSignature} 另行判定，
     * 不靠名称区分，避免同药不同剂量被误合并。
     */
    public static String normalizeItemName(String itemName) {
        if (itemName == null) {
            return "";
        }
        String name = stripActionPrefixes(itemName.trim());
        Matcher suffix = ROUTE_SUFFIX.matcher(name);
        if (suffix.find() && suffix.start() >= 2) {
            name = name.substring(0, suffix.start());
        }
        return DOSAGE_TOKEN.matcher(name).replaceAll("")
                .replaceAll("[\\s，。；;、,.:：()（）\\[\\]【】\\-_/]+", "")
                .toLowerCase(Locale.ROOT);
    }

    /** 项目名内嵌的剂量规格签名（如「阿司匹林100mg」→「100mg」）；无剂量返回空串。 */
    public static String dosageSignature(String itemName) {
        if (itemName == null) {
            return "";
        }
        Matcher matcher = DOSAGE_TOKEN.matcher(itemName);
        String last = "";
        while (matcher.find()) {
            last = matcher.group().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        }
        return last;
    }

    private static String itemNameOf(String segment) {
        String name = drugName(segment);
        if (!"未命名医嘱项".equals(name)) {
            return name;
        }
        String cleaned = stripVerbPrefix(segment)
                .replaceAll("(?i)Q(4|6|8|12)H|QOD|QN|QD|BID|TID", " ")
                .replaceAll("\\d{1,3}\\s*天", " ")
                .replaceAll("[一二两三四五六七八九十]{1,3}\\s*天", " ")
                .replaceAll("(每日一次|每日两次|每日三次|一日一次|一日两次|一日三次|每\\d+小时|每晚|睡前|隔日)", " ")
                .replaceAll("(长期|临时|备用)?医嘱.*$", "")
                .replaceAll("[，,].*$", "")
                .trim()
                .replaceAll("\\s+", "");
        // 「输液」本身即项目名；带药名时去掉尾部途径词，如「头孢曲松输液」→「头孢曲松」。
        if (cleaned.length() > 2) {
            cleaned = cleaned.replaceAll("(静脉滴注|静脉注射|静滴|静推|输液|口服|肌注|皮下注射|雾化吸入)$", "");
        }
        // 途径/动词作前缀同样剥离：「口服阿司匹林」→「阿司匹林」、「复查尿常规」→「尿常规」，
        // 否则价格目录匹配不到（零价草稿）且去重判异。
        cleaned = stripActionPrefixes(cleaned);
        return cleaned.isEmpty() ? "未命名医嘱项" : clip(cleaned, 60);
    }

    private static String drugName(String utterance) {
        Matcher matcher = DRUG.matcher(utterance);
        if (matcher.find()) {
            String name = matcher.group(1).replaceAll("[与和并].*$", "").trim();
            if (!name.isEmpty()) {
                // 先剥途径前缀再截尾部途径/频次词：旧顺序下「开立口服阿司匹林…」会被
                // 「(口服).*$」整段截没，退化为未命名/零价草稿。
                String cleaned = stripActionPrefixes(name)
                        .replaceAll("(?i)Q(4|6|8|12)H|QOD|QN|QD|BID|TID", " ")
                        .replaceAll("\\d{1,3}\\s*天", " ")
                        .replaceAll("(静脉滴注|静脉注射|静滴|静推|输液|口服|肌注|皮下注射|雾化吸入).*$", "")
                        .replaceAll("(每日一次|每日两次|每日三次|一日一次|一日两次|一日三次|每\\d+小时|每晚|睡前|隔日).*$", "")
                        .trim().replaceAll("\\s+", "");
                if (!cleaned.isEmpty()) {
                    return clip(cleaned, 255);
                }
            }
        }
        return "未命名医嘱项";
    }

    private static String clip(String value, int max) {
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
