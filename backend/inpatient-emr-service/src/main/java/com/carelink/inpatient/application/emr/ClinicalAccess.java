package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.AuditPort;
import com.carelink.inpatient.application.port.OutpatientPort;
import com.carelink.inpatient.application.port.OutpatientPort.RegistrationSummary;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.persistence.entity.EmrRecordEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientApplicationEntity;
import com.carelink.inpatient.infrastructure.persistence.entity.InpatientEncounterEntity;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import com.carelink.inpatient.infrastructure.security.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Objects;

/**
 * 住院数据范围判定。
 *
 * <p><b>科室放行信任边界（口径）</b>：登录令牌下发的 actor.departmentId 被视为可信的
 * 本人所属科室；同科室医护可跨病区读取本科室患者（值班/交接/会诊协作需要，且部分
 * 账号 wardIds 未下发、责任关系未全覆盖，现阶段收紧到仅责任人+会诊会误伤正常流程）。
 * 这意味着同科室是比病区/责任人更宽的放行依据，因此<b>仅靠科室命中放行</b>（非管理员/
 * 质控、非责任人、非授权病区）时，assert 入口必须写审计（AuditPort 落审计表 +
 * 结构化日志，动作 DEPARTMENT_SCOPE_READ/WRITE），以便事后追溯跨病区读取。
 * 列表过滤用的 canRead* 只做布尔判定、不逐行审计（避免列表刷屏），单条读取的
 * assert 入口负责审计。待 wardIds/责任关系/会诊授权数据可靠下发后，应收紧或移除
 * 科室单独放行，届时同步删除本审计分支。
 */
public final class ClinicalAccess {

    private static final Logger log = LoggerFactory.getLogger(ClinicalAccess.class);
    private static final String OUTPATIENT_DENIED = "无权导出或下载该门诊病历";

    /** 科室单独放行审计动作编码（落审计表 action 列）。 */
    static final String DEPARTMENT_SCOPE_READ = "DEPARTMENT_SCOPE_READ";
    static final String DEPARTMENT_SCOPE_WRITE = "DEPARTMENT_SCOPE_WRITE";

    /**
     * 科室放行审计端口：静态工具类无构造注入，由 ClinicalAccessAuditConfig 在
     * Spring 启动时装配；未装配（手动单测）时只打结构化日志，不阻断业务。
     */
    private static volatile AuditPort auditPort;

    public static void setAuditPort(AuditPort port) {
        auditPort = port;
    }

    /** 放行依据分类：DEPARTMENT 表示仅靠科室命中（最宽依据），须审计。 */
    private enum AccessBasis {
        ADMIN_QC, RESPONSIBLE, WARD, DEPARTMENT, DENIED
    }

    private ClinicalAccess() {
    }

    /** 仅靠科室命中放行时写审计：结构化日志恒打，AuditPort 已装配则落审计表；审计失败不阻断。 */
    private static void auditDepartmentScope(
            AuthenticatedActor actor, String action, String bizType, Object bizId,
            Long departmentId, Long wardId) {
        String traceId = TraceContext.currentTraceId();
        String resolvedBizId = bizId != null ? String.valueOf(bizId)
                : departmentId != null ? String.valueOf(departmentId) : "UNKNOWN";
        log.info("department_scope_access action={} actorId={} roles={} actorDepartmentId={} "
                        + "departmentId={} wardId={} bizType={} bizId={} traceId={}",
                action, actor.userId(), actor.roles(), actor.departmentId(),
                departmentId, wardId, bizType, resolvedBizId, traceId);
        AuditPort port = auditPort;
        if (port == null) {
            return;
        }
        try {
            port.log(new AuditPort.AuditEvent(
                    actor.userId(), action, bizType, resolvedBizId, traceId,
                    OffsetDateTime.now(ZoneOffset.UTC)));
        } catch (RuntimeException ex) {
            log.warn("科室放行审计记录失败，已忽略 action={} bizType={} bizId={} error={}",
                    action, bizType, resolvedBizId, ex.toString());
        }
    }

    private static boolean sameDepartment(AuthenticatedActor actor, Long departmentId) {
        return departmentId != null && actor.departmentId() != null
                && Long.toString(departmentId).equals(actor.departmentId().trim());
    }

    private static boolean wardHit(AuthenticatedActor actor, Long wardId, String wardCode) {
        return (wardId != null && actor.canAccessWard(Long.toString(wardId)))
                || (wardCode != null && actor.canAccessWard(wardCode));
    }

    /**
     * 护士长病区管理回落：联调下余组护士科室 201、wardIds 未下发（为空），
     * 与本地病区科室 1001 未对齐。HEAD_NURSE 视为本地病区管理角色，
     * 仅在 wardIds 为空时回落到本地病区级入口（调用方须确认目标为本地
     * ACTIVE 病区，或患者已落本地病区）；wardIds 非空时尊重既有授权范围，
     * 不放大到全院。普通 NURSE 写入口不走此回落，只认责任患者与指派任务；
     * 读入口走 isNurseWardReader 病区级读（见下）。
     */
    public static boolean isHeadNurseWardManager(AuthenticatedActor actor) {
        return actor != null && actor.isHeadNurseWardManager();
    }

    /** 护士长管理回落 + 目标病区为本地 ACTIVE 病区时放行病区级入口（写）。 */
    public static boolean canManageLocalWard(AuthenticatedActor actor, String wardStatus) {
        return isHeadNurseWardManager(actor) && "ACTIVE".equals(wardStatus);
    }

    /**
     * 护士病区级读回落：NURSE/HEAD_NURSE 且 wardIds 未下发时只读本地病区级
     * 数据；wardIds 非空尊重授权。写入口不得用本判定放行。
     */
    public static boolean isNurseWardReader(AuthenticatedActor actor) {
        return actor != null && actor.isNurseWardReader();
    }

    /** 护士病区级读 + 目标病区为本地 ACTIVE 病区时放行病区级读入口。 */
    public static boolean canReadLocalWard(AuthenticatedActor actor, String wardStatus) {
        return isNurseWardReader(actor) && "ACTIVE".equals(wardStatus);
    }

    public static void assertCanRead(AuthenticatedActor actor, Long departmentId, Long wardId, String wardCode) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        AccessBasis basis = wardBasis(actor, departmentId, wardId, wardCode);
        if (basis == AccessBasis.DENIED) {
            throw new DomainExceptions.AccessDeniedForResourceException(
                    actor.isStaff() ? "无权访问该患者的住院数据" : "患者角色不能访问住院病历数据");
        }
        if (basis == AccessBasis.DEPARTMENT) {
            auditDepartmentScope(actor, DEPARTMENT_SCOPE_READ, "WARD", wardId, departmentId, wardId);
        }
    }

    /**
     * 病区/科室读范围判定（列表过滤用）：ADMIN/QC 放行，病区命中或科室一致放行，其余拒绝。
     * 仅布尔判定不审计；单条读取走 assert 入口，科室单独放行在那里写审计（见类注释）。
     */
    public static boolean canReadWard(
            AuthenticatedActor actor, Long departmentId, Long wardId, String wardCode) {
        return wardBasis(actor, departmentId, wardId, wardCode) != AccessBasis.DENIED;
    }

    private static AccessBasis wardBasis(
            AuthenticatedActor actor, Long departmentId, Long wardId, String wardCode) {
        if (actor == null || !actor.isStaff()) {
            return AccessBasis.DENIED;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return AccessBasis.ADMIN_QC;
        }
        if (wardHit(actor, wardId, wardCode)) {
            return AccessBasis.WARD;
        }
        // 护士 wardIds 未下发：本地病区（wardId 非空即本地病区记录）病区级读放行
        // （普通护士与护士长同口径）；病区列表类调用方已按 ACTIVE 过滤候选，
        // 写入口另走 assertNurseWardScope 的护士长管理回落 + ACTIVE 校验，不随读放大。
        if (wardId != null && isNurseWardReader(actor)) {
            return AccessBasis.WARD;
        }
        if (sameDepartment(actor, departmentId)) {
            return AccessBasis.DEPARTMENT;
        }
        return AccessBasis.DENIED;
    }

    /**
     * 核心读接口（病历/医嘱/住院）数据范围：与费用模块病区口径一致并叠加责任范围，
     * 避免责任医生/护士未下发 wardIds 时被误伤。放行任一：管理员/质控（合法跨病区，
     * 与费用/病历归档/AI 模块一致）；病区 ID 或编码命中 wardIds；收治科室与登录科室
     * 一致（assertCanRead 既有口径）；本人为责任主治/住院医师（doctorId）或责任护士
     * （nurseId）。doctorId/nurseId 由调用方按需解析，未解析传 null 时只按病区/科室判。
     */
    public static boolean canReadEncounter(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            Long doctorId,
            Long nurseId
    ) {
        return encounterBasis(actor, encounter, wardCode, doctorId, nurseId) != AccessBasis.DENIED;
    }

    private static AccessBasis encounterBasis(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            Long doctorId,
            Long nurseId
    ) {
        if (actor == null || encounter == null || !actor.isStaff()) {
            return AccessBasis.DENIED;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return AccessBasis.ADMIN_QC;
        }
        if (doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                || doctorId.equals(encounter.getResidentDoctorId()))) {
            return AccessBasis.RESPONSIBLE;
        }
        if (nurseId != null && nurseId.equals(encounter.getPrimaryNurseId())) {
            return AccessBasis.RESPONSIBLE;
        }
        if (wardHit(actor, encounter.getWardId(), wardCode)) {
            return AccessBasis.WARD;
        }
        // 护士 wardIds 未下发且患者已落本地病区：病区级读放行（医嘱/病历/住院
        // 详情/过敏/AI 历史等读入口，普通护士与护士长同口径）；未落病区不放行。
        // 写入口各自另有责任/指派/护士长判定，不因读放行而放大。
        if (encounter.getWardId() != null && isNurseWardReader(actor)) {
            return AccessBasis.WARD;
        }
        if (sameDepartment(actor, encounter.getAdmittingDepartmentId())) {
            return AccessBasis.DEPARTMENT;
        }
        return AccessBasis.DENIED;
    }

    public static void assertEncounterRead(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            Long doctorId,
            Long nurseId,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        AccessBasis basis = encounterBasis(actor, encounter, wardCode, doctorId, nurseId);
        if (basis == AccessBasis.DENIED) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
        if (basis == AccessBasis.DEPARTMENT) {
            auditDepartmentScope(actor, DEPARTMENT_SCOPE_READ, "INPATIENT_ENCOUNTER",
                    encounter.getId(), encounter.getAdmittingDepartmentId(), encounter.getWardId());
        }
    }

    /**
     * 入院申请读范围：管理员/质控放行；申请医生本人（doctorId）放行；拟收治科室或
     * 申请科室与登录科室一致放行；护士长等按病区授权时，其病区所属科室集合
     * （wardDepartmentIds）命中拟收治科室放行。均不命中拒绝跨科室读取申请单。
     */
    public static boolean canReadApplication(
            AuthenticatedActor actor,
            InpatientApplicationEntity application,
            Long doctorId,
            Collection<Long> wardDepartmentIds
    ) {
        return applicationBasis(actor, application, doctorId, wardDepartmentIds) != AccessBasis.DENIED;
    }

    private static AccessBasis applicationBasis(
            AuthenticatedActor actor,
            InpatientApplicationEntity application,
            Long doctorId,
            Collection<Long> wardDepartmentIds
    ) {
        if (actor == null || application == null || !actor.isStaff()) {
            return AccessBasis.DENIED;
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return AccessBasis.ADMIN_QC;
        }
        if (doctorId != null && doctorId.equals(application.getApplicantDoctorId())) {
            return AccessBasis.RESPONSIBLE;
        }
        // 授权病区所属科室命中属病区授权的延伸，不按科室单独放行审计
        if (wardDepartmentIds != null
                && application.getTargetDepartmentId() != null
                && wardDepartmentIds.contains(application.getTargetDepartmentId())) {
            return AccessBasis.WARD;
        }
        String departmentId = actor.departmentId() == null ? null : actor.departmentId().trim();
        if (departmentId != null && !departmentId.isEmpty()
                && (departmentId.equals(text(application.getTargetDepartmentId()))
                || departmentId.equals(text(application.getApplicantDepartmentId())))) {
            return AccessBasis.DEPARTMENT;
        }
        return AccessBasis.DENIED;
    }

    public static void assertApplicationRead(
            AuthenticatedActor actor,
            InpatientApplicationEntity application,
            Long doctorId,
            Collection<Long> wardDepartmentIds,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        AccessBasis basis = applicationBasis(actor, application, doctorId, wardDepartmentIds);
        if (basis == AccessBasis.DENIED) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
        if (basis == AccessBasis.DEPARTMENT) {
            auditDepartmentScope(actor, DEPARTMENT_SCOPE_READ, "INPATIENT_APPLICATION",
                    application.getId(), application.getTargetDepartmentId(), null);
        }
    }

    private static String text(Long value) {
        return value == null ? null : Long.toString(value);
    }

    /**
     * 住院读范围断言（懒解析责任人）：病区/科室/管理员质控已命中时不调用 StaffPort；
     * 未命中才解析医生/护士档案核对责任关系，避免高频读接口无谓 Feign。
     */
    public static void assertEncounterRead(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            StaffPort staffPort,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        AccessBasis basis = encounterBasis(actor, encounter, wardCode, null, null);
        if (basis != AccessBasis.DENIED) {
            if (basis == AccessBasis.DEPARTMENT) {
                auditDepartmentScope(actor, DEPARTMENT_SCOPE_READ, "INPATIENT_ENCOUNTER",
                        encounter.getId(), encounter.getAdmittingDepartmentId(), encounter.getWardId());
            }
            return;
        }
        Long doctorId = resolveDoctorId(actor, staffPort);
        Long nurseId = resolveNurseId(actor, staffPort);
        if (!canReadEncounter(actor, encounter, wardCode, doctorId, nurseId)) {
            throw new DomainExceptions.AccessDeniedForResourceException(message);
        }
    }

    /**
     * 本人是否为该住院记录责任人：责任主治/住院医师（doctorId）或责任护士（nurseId）。
     * 联调口径下登录科室/病区编号与本地主数据未对齐、wardIds 未下发时，
     * 责任关系是唯一可靠依据，全站病区校验统一以此回落（不放大到同科室）。
     */
    public static boolean isResponsible(
            AuthenticatedActor actor, InpatientEncounterEntity encounter, StaffPort staffPort) {
        if (actor == null || encounter == null || !actor.isStaff()
                || actor.isOutpatientWorkstation()) {
            return false;
        }
        Long doctorId = resolveDoctorId(actor, staffPort);
        if (doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                || doctorId.equals(encounter.getResidentDoctorId()))) {
            return true;
        }
        Long nurseId = resolveNurseId(actor, staffPort);
        return nurseId != null && nurseId.equals(encounter.getPrimaryNurseId());
    }

    /**
     * 病区级读断言：病区命中、护士病区级读（wardIds 未下发且患者已落本地
     * 病区）或责任关系任一放行。仅用于只读入口（费用列表/账户、出院流程
     * 查询、护理级别汇总）；写入口仍用 assertWardOrResponsible。
     */
    public static void assertWardReadOrResponsible(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            StaffPort staffPort,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (encounter != null && encounter.getWardId() != null && isNurseWardReader(actor)) {
            return;
        }
        assertWardOrResponsible(actor, encounter, wardCode, staffPort, message);
    }

    /** 病区命中（或管理员/质控）放行；未命中回落责任关系；均不命中拒绝。写入口口径。 */
    public static void assertWardOrResponsible(
            AuthenticatedActor actor,
            InpatientEncounterEntity encounter,
            String wardCode,
            StaffPort staffPort,
            String message
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (encounter != null && wardHit(actor, encounter.getWardId(), wardCode)) {
            return;
        }
        if (isResponsible(actor, encounter, staffPort)) {
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException(message);
    }

    /** 病区级列表回落：返回本人责任的住院记录编号集合（无责任关系为空集）。 */
    public static java.util.Set<Long> responsibleEncounterIds(
            AuthenticatedActor actor,
            Collection<InpatientEncounterEntity> encounters,
            StaffPort staffPort
    ) {
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        if (actor == null || encounters == null || encounters.isEmpty()) {
            return ids;
        }
        Long doctorId = resolveDoctorId(actor, staffPort);
        Long nurseId = resolveNurseId(actor, staffPort);
        if (doctorId == null && nurseId == null) {
            return ids;
        }
        for (InpatientEncounterEntity encounter : encounters) {
            if (encounter == null || encounter.getId() == null) {
                continue;
            }
            if ((doctorId != null && (doctorId.equals(encounter.getAttendingDoctorId())
                    || doctorId.equals(encounter.getResidentDoctorId())))
                    || (nurseId != null && nurseId.equals(encounter.getPrimaryNurseId()))) {
                ids.add(encounter.getId());
            }
        }
        return ids;
    }

    /** 当前登录人的医生编号；非医生角色或档案不可用返回 null（不抛错，交由范围判定拒绝）。 */
    public static Long resolveDoctorId(AuthenticatedActor actor, StaffPort staffPort) {
        if (actor == null || staffPort == null
                || actor.roles().stream().noneMatch(RoleCode::isClinicalDoctor)) {
            return null;
        }
        try {
            StaffPort.DoctorIdentity identity = staffPort.getDoctorByUser(actor.userId());
            if (identity == null || identity.doctorId() == null || identity.doctorId().isBlank()) {
                return null;
            }
            return Long.valueOf(identity.doctorId().trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** 当前登录人的护士编号；非护士角色或档案不可用返回 null。 */
    public static Long resolveNurseId(AuthenticatedActor actor, StaffPort staffPort) {
        if (actor == null || staffPort == null
                || (!actor.hasRole(RoleCode.NURSE) && !actor.hasRole(RoleCode.HEAD_NURSE))) {
            return null;
        }
        try {
            StaffPort.NurseIdentity identity = staffPort.getNurseByUser(actor.userId());
            if (identity == null || identity.nurseId() == null || identity.nurseId().isBlank()) {
                return null;
            }
            return Long.valueOf(identity.nurseId().trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * D-02 护士/护士长病区数据范围（写操作）：与既有读范围（assertCanRead）一致，
     * 目标病区命中其 wardIds（病区 ID 或编码任一）或病区所属科室与 actor 科室一致时放行；
     * 普通护士 wardIds 为空写入口 fail-closed（责任/指派回落由调用方判定，病区级读不放大写）；护士长 wardIds 为空走本地 ACTIVE 病区管理回落（见重载）。
     * 目标病区未知（wardId=null）时同样只认科室命中。主任/管理员/质控不受此限。
     */
    public static void assertNurseWardScope(
            AuthenticatedActor actor, Long wardId, String wardCode, Long wardDepartmentId) {
        assertNurseWardScope(actor, wardId, wardCode, wardDepartmentId, false);
    }

    /**
     * 同上，另加护士长管理回落：HEAD_NURSE 且 wardIds 未下发（为空）、目标为
     * 本地 ACTIVE 病区（localActiveWard 由调用方按病区状态/本地存在性确认）时放行
     * 病区级写入口（分床/加床/入院接收/医嘱校对等）。wardIds 非空的护士长仍只认
     * 授权病区/科室；普通护士的责任/指派回落由调用方在进入本校验前判定。
     */
    public static void assertNurseWardScope(
            AuthenticatedActor actor, Long wardId, String wardCode, Long wardDepartmentId,
            boolean localActiveWard) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        boolean nurse = actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE);
        if (!nurse || actor.hasRole(RoleCode.CHIEF)
                || actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        if (wardId != null && (actor.canAccessWard(Long.toString(wardId))
                || (wardCode != null && actor.canAccessWard(wardCode)))) {
            return;
        }
        if (localActiveWard && isHeadNurseWardManager(actor)) {
            return;
        }
        if (sameDepartment(actor, wardDepartmentId)) {
            // 写操作仅靠科室命中（跨授权病区）：同读口径写审计，动作区分 WRITE
            auditDepartmentScope(actor, DEPARTMENT_SCOPE_WRITE, "WARD", wardId, wardDepartmentId, wardId);
            return;
        }
        throw new DomainExceptions.AccessDeniedForResourceException("无权操作该病区的数据");
    }

    public static boolean outpatient(EmrRecordEntity record) {
        return record.getEncounterId() == null || EmrRules.OUTPATIENT.equals(record.getEmrCategory());
    }

    /**
     * 门诊只读：管理员与质控放行；医生须为作者或签名人，且科室、挂号归属一致。护士与其他医生拒绝。
     */
    public static void assertOutpatientRead(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            StaffPort staffPort,
            OutpatientPort outpatientPort
    ) {
        assertOutpatientRead(actor, record, staffPort, outpatientPort, OUTPATIENT_DENIED, false);
    }

    /**
     * 门诊病历正文/版本读范围：与导出同口径（作者或签名人 + 科室 + 挂号归属，
     * 管理员/质控放行），但门诊接诊的纯 DOCTOR 作者是合法读者，不误伤。
     */
    public static void assertOutpatientRecordRead(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            StaffPort staffPort,
            OutpatientPort outpatientPort
    ) {
        assertOutpatientRead(actor, record, staffPort, outpatientPort, "无权查看该门诊病历", true);
    }

    private static void assertOutpatientRead(
            AuthenticatedActor actor,
            EmrRecordEntity record,
            StaffPort staffPort,
            OutpatientPort outpatientPort,
            String deniedMessage,
            boolean allowBaseDoctor
    ) {
        if (actor == null) {
            throw new DomainExceptions.AccessDeniedForResourceException("未登录或登录已失效");
        }
        if (!actor.isStaff()) {
            throw new DomainExceptions.AccessDeniedForResourceException(deniedMessage);
        }
        if (actor.hasRole(RoleCode.ADMIN) || actor.hasRole(RoleCode.QC_OFFICER)) {
            return;
        }
        boolean clinicalDoctor = actor.hasRole(RoleCode.RESIDENT) || actor.hasRole(RoleCode.ATTENDING)
                || actor.hasRole(RoleCode.CHIEF) || (allowBaseDoctor && actor.hasRole(RoleCode.DOCTOR));
        if (actor.hasRole(RoleCode.NURSE) || actor.hasRole(RoleCode.HEAD_NURSE) || !clinicalDoctor) {
            throw new DomainExceptions.AccessDeniedForResourceException(deniedMessage);
        }
        StaffPort.DoctorBrief doctor = requireDoctor(actor, record.getDepartmentId(), staffPort);
        long doctorId = EmrIds.parse(doctor.doctorId(), "医生编号");
        boolean party = Objects.equals(record.getAuthorDoctorId(), doctorId) || Objects.equals(record.getSignedBy(), doctorId);
        if (!party || !sameDepartment(doctor, record.getDepartmentId()) || !registrationOwned(record, doctorId, outpatientPort)) {
            throw new DomainExceptions.AccessDeniedForResourceException(deniedMessage);
        }
    }

    private static StaffPort.DoctorBrief requireDoctor(AuthenticatedActor actor, Long departmentId, StaffPort staffPort) {
        // 档案核对不带科室过滤（COM-07 科室不匹配同样 404）；科室归属由 sameDepartment 显式判定。
        return staffPort.requireActiveDoctorByUser(actor.userId());
    }

    private static boolean sameDepartment(StaffPort.DoctorBrief doctor, Long departmentId) {
        if (departmentId == null || doctor.departments() == null) {
            return false;
        }
        String expected = Long.toString(departmentId);
        for (StaffPort.DoctorDepartment department : doctor.departments()) {
            if (department != null && expected.equals(department.departmentId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean registrationOwned(EmrRecordEntity record, long doctorId, OutpatientPort outpatientPort) {
        if (record.getRegistrationId() == null || record.getPatientId() == null) {
            return false;
        }
        try {
            RegistrationSummary summary = outpatientPort.getRegistrationSummary(
                    EmrIds.text(record.getRegistrationId()), EmrIds.text(record.getPatientId()));
            if (summary == null || !Objects.equals(summary.patientId(), EmrIds.text(record.getPatientId()))) {
                return false;
            }
            if (record.getDepartmentId() != null
                    && summary.departmentId() != null
                    && !summary.departmentId().equals(EmrIds.text(record.getDepartmentId()))) {
                return false;
            }
            if (summary.doctorId() == null || summary.doctorId().isBlank()) {
                return true;
            }
            return summary.doctorId().equals(Long.toString(doctorId))
                    || Objects.equals(record.getAuthorDoctorId(), doctorId)
                    || Objects.equals(record.getSignedBy(), doctorId);
        } catch (RuntimeException ex) {
            return false;
        }
    }
}
