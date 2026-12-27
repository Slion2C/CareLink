package com.carelink.inpatient.application.ai;

import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;

import java.util.Set;

import static com.carelink.inpatient.application.ai.AssistantClinicalFormatter.containsAny;

/**
 * 助手页面导航：关键词到路由的确定性映射与工作站（门诊/住院）路由门禁。
 * 从 AssistantChatService 抽出，聊天编排只调用判定结果。
 */
final class AssistantNavigationSupport {

    private static final Set<String> OUTPATIENT_NAV_ROUTES = Set.of("/outpatient", "/consultations", "/emr", "/profile");
    private static final Set<String> INPATIENT_FORBIDDEN_NAV_ROUTES = Set.of("/outpatient", "/consultations");

    private AssistantNavigationSupport() {
    }

    static String resolve(String message) {
        if (containsAny(message, "医嘱", "开药", "处方")) return "/orders";
        if (containsAny(message, "床位", "病床", "床", "空床")) return "/beds";
        if (containsAny(message, "病历", "病程", "记录")) return "/emr";
        if (containsAny(message, "护理", "护士站", "派工", "输液")) return "/nursing";
        if (containsAny(message, "交接", "危急值", "交班")) return "/handover";
        if (containsAny(message, "出院", "结算", "结账")) return "/discharge";
        if (containsAny(message, "质控", "质量")) return "/qc";
        if (containsAny(message, "入院", "收住院", "新病人", "住院申请")) return "/admissions";
        if (containsAny(message, "问诊", "问病", "接诊")) return "/consultations";
        if (containsAny(message, "门诊")) return "/outpatient";
        if (containsAny(message, "配置", "设置", "字典")) return "/config";
        if (containsAny(message, "个人信息", "我的记忆", "个人页")) return "/profile";
        if (containsAny(message, "首页", "工作台", "主页", "待办")) return "/";
        return null;
    }

    static String resolve(String message, AuthenticatedActor actor) {
        String target = resolve(message);
        return allowed(target, actor) ? target : null;
    }

    static boolean allowed(String path, AuthenticatedActor actor) {
        if (path == null || actor == null) {
            return true;
        }
        if (actor.isOutpatientWorkstation()) {
            return OUTPATIENT_NAV_ROUTES.contains(path);
        }
        if (actor.isInpatientWorkstation()) {
            return !INPATIENT_FORBIDDEN_NAV_ROUTES.contains(path);
        }
        return true;
    }

    static String restrictedMessage(AuthenticatedActor actor) {
        if (actor != null && actor.isOutpatientWorkstation()) {
            return "当前为门诊医生工作站，无法跳转到住院模块。";
        }
        return "当前为住院工作站，无法跳转到门诊模块。";
    }

    static String label(String path) {
        return switch (path) {
            case "/orders" -> "住院医嘱";
            case "/beds" -> "病区床位看板";
            case "/emr" -> "电子病历";
            case "/nursing" -> "护理任务与工作量";
            case "/handover" -> "危急值与交接班";
            case "/discharge" -> "出院准备与结算";
            case "/qc" -> "质控看板";
            case "/admissions" -> "入院申请与接收";
            case "/consultations" -> "医生问病";
            case "/outpatient" -> "门诊医生站";
            case "/config" -> "基础配置管理";
            case "/profile" -> "个人信息";
            default -> "工作台首页";
        };
    }
}
