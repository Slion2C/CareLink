package com.carelink.inpatient.application.auth;

import com.carelink.inpatient.application.config.ConfigModels.WardView;
import com.carelink.inpatient.application.config.WardConfigService;
import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.infrastructure.security.ActorContext;
import com.carelink.inpatient.infrastructure.security.AuthenticatedActor;
import com.carelink.inpatient.infrastructure.security.RoleCode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 当前登录人员个人资料聚合服务（GET /api/inpatient/v1/auth/me）。
 * 严格汇总真实身份、余组人员/医护/科室主数据与本院病区配置，任何单点远端查询失败均优雅降级，
 * 绝不虚构工号、科室或执业信息。
 */
@Service
public class UserProfileService {

    private final StaffPort staffPort;
    private final WardConfigService wardConfigService;

    public UserProfileService(StaffPort staffPort, WardConfigService wardConfigService) {
        this.staffPort = staffPort;
        this.wardConfigService = wardConfigService;
    }

    public UserProfileView currentProfile() {
        AuthenticatedActor actor = ActorContext.requireStaff();
        String userId = actor.userId();
        String displayName = text(actor.username());
        String accountStatus = null;
        String staffType = inferStaffType(actor.roles());
        String staffId = null;
        String employeeNo = null;
        String title = null;
        String nurseType = null;
        String specialty = null;
        List<String> specialtyTags = List.of();
        String departmentId = text(actor.departmentId());
        String departmentName = null;
        String departmentCode = null;
        Boolean outpatientEnabled = null;
        List<DepartmentItem> departments = List.of();

        StaffPort.UserBrief user = safeGetUser(userId);
        if (user != null) {
            if (text(user.realName()) != null) {
                displayName = text(user.realName());
            }
            accountStatus = text(user.status());
        }

        if ("NURSE".equals(staffType)) {
            StaffPort.NurseIdentity identity = safeGetNurseByUser(userId);
            if (identity != null) {
                staffId = text(identity.nurseId());
                if (departmentId == null) {
                    departmentId = text(identity.departmentId());
                }
                nurseType = text(identity.nurseType());
                if (accountStatus == null) {
                    accountStatus = text(identity.status());
                }
            }
            if (staffId != null) {
                StaffPort.NurseBrief brief = safeGetNurse(staffId);
                if (brief != null) {
                    if (text(brief.nurseName()) != null) {
                        displayName = text(brief.nurseName());
                    }
                    employeeNo = text(brief.employeeNo());
                    title = text(brief.title());
                    if (text(brief.nurseType()) != null) {
                        nurseType = text(brief.nurseType());
                    }
                    if (text(brief.departmentId()) != null) {
                        departmentId = text(brief.departmentId());
                    }
                    departmentName = text(brief.departmentName());
                    if (accountStatus == null) {
                        accountStatus = text(brief.status());
                    }
                }
            }
        } else if ("DOCTOR".equals(staffType)) {
            StaffPort.DoctorIdentity identity = safeGetDoctorByUser(userId);
            if (identity != null) {
                staffId = text(identity.doctorId());
                if (text(identity.doctorName()) != null) {
                    displayName = text(identity.doctorName());
                }
                if (departmentId == null) {
                    departmentId = text(identity.departmentId());
                }
                departmentName = text(identity.departmentName());
                if (accountStatus == null) {
                    accountStatus = text(identity.status());
                }
            }
            if (staffId != null) {
                StaffPort.DoctorBrief brief = safeGetDoctor(staffId);
                if (brief != null) {
                    if (text(brief.doctorName()) != null) {
                        displayName = text(brief.doctorName());
                    }
                    employeeNo = text(brief.employeeNo());
                    title = text(brief.title());
                    specialty = text(brief.specialty());
                    if (brief.specialtyTags() != null) {
                        specialtyTags = brief.specialtyTags().stream()
                                .map(UserProfileService::text)
                                .filter(tag -> tag != null)
                                .distinct()
                                .toList();
                    }
                    if (brief.departments() != null && !brief.departments().isEmpty()) {
                        departments = brief.departments().stream()
                                .filter(dept -> dept != null && text(dept.departmentId()) != null)
                                .map(dept -> new DepartmentItem(
                                        text(dept.departmentId()),
                                        text(dept.departmentName()),
                                        dept.primary(),
                                        dept.outpatientEnabled()))
                                .toList();
                        outpatientEnabled = departments.stream().anyMatch(DepartmentItem::outpatientEnabled);
                        DepartmentItem primary = departments.stream()
                                .filter(DepartmentItem::primary)
                                .findFirst()
                                .orElse(departments.get(0));
                        if (departmentId == null) {
                            departmentId = primary.departmentId();
                        }
                        if (departmentName == null) {
                            departmentName = primary.departmentName();
                        }
                    }
                    if (accountStatus == null) {
                        accountStatus = text(brief.status());
                    }
                }
            }
        }

        if (departmentId != null) {
            StaffPort.DepartmentBrief dept = safeGetDepartment(departmentId);
            if (dept != null) {
                departmentCode = text(dept.departmentCode());
                if (departmentName == null) {
                    departmentName = text(dept.departmentName());
                }
            }
        }

        WardResolution wardResolution = resolveWards(actor, departmentId);
        List<String> roleNames = actor.roles().stream()
                .map(Enum::name)
                .sorted()
                .toList();

        return new UserProfileView(
                userId,
                displayName,
                roleNames,
                actor.workstation() == null ? null : actor.workstation().name(),
                accountStatus,
                staffType,
                staffId,
                employeeNo,
                title,
                nurseType,
                departmentId,
                departmentName,
                departmentCode,
                specialty,
                specialtyTags,
                outpatientEnabled,
                departments,
                wardResolution.scopeType(),
                wardResolution.wards()
        );
    }

    private WardResolution resolveWards(AuthenticatedActor actor, String departmentId) {
        List<WardView> activeWards = safeListActiveWards();
        boolean hospitalWide = actor.roles().contains(RoleCode.ADMIN)
                || actor.roles().contains(RoleCode.QC_OFFICER);
        if (hospitalWide) {
            return new WardResolution("ALL", toWardItems(activeWards));
        }
        Set<String> explicitWardIds = actor.wardIds() == null ? Set.of() : actor.wardIds();
        if (!explicitWardIds.isEmpty()) {
            List<WardItem> matched = activeWards.stream()
                    .filter(ward -> explicitWardIds.contains(ward.wardId()))
                    .map(UserProfileService::toWardItem)
                    .toList();
            if (!matched.isEmpty()) {
                return new WardResolution("SCOPED", matched);
            }
            List<WardItem> fallback = explicitWardIds.stream()
                    .map(id -> new WardItem(id, null, null, null))
                    .toList();
            return new WardResolution("SCOPED", fallback);
        }
        if (departmentId != null) {
            List<WardItem> deptWards = activeWards.stream()
                    .filter(ward -> departmentId.equals(ward.departmentId()))
                    .map(UserProfileService::toWardItem)
                    .toList();
            if (!deptWards.isEmpty()) {
                return new WardResolution("DEPARTMENT", deptWards);
            }
        }
        return new WardResolution("ALL", toWardItems(activeWards));
    }

    private static List<WardItem> toWardItems(List<WardView> wards) {
        List<WardItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (WardView ward : wards) {
            if (ward != null && ward.wardId() != null && seen.add(ward.wardId())) {
                items.add(toWardItem(ward));
            }
        }
        items.sort(Comparator.comparing(item -> item.wardCode() == null ? "" : item.wardCode()));
        return items;
    }

    private static WardItem toWardItem(WardView ward) {
        return new WardItem(ward.wardId(), text(ward.wardCode()), text(ward.wardName()), text(ward.location()));
    }

    private static String inferStaffType(Set<RoleCode> roles) {
        if (roles == null || roles.isEmpty()) {
            return "STAFF";
        }
        if (roles.contains(RoleCode.HEAD_NURSE) || roles.contains(RoleCode.NURSE)) {
            return "NURSE";
        }
        if (roles.contains(RoleCode.CHIEF)
                || roles.contains(RoleCode.ATTENDING)
                || roles.contains(RoleCode.RESIDENT)
                || roles.contains(RoleCode.DOCTOR)
                || roles.contains(RoleCode.EXAM_DOCTOR)) {
            return "DOCTOR";
        }
        if (roles.contains(RoleCode.ADMIN)) {
            return "ADMIN";
        }
        if (roles.contains(RoleCode.QC_OFFICER)) {
            return "QC";
        }
        if (roles.contains(RoleCode.PHARMACIST)) {
            return "PHARMACIST";
        }
        return "STAFF";
    }

    private StaffPort.UserBrief safeGetUser(String userId) {
        if (staffPort == null || userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return staffPort.getUser(userId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private StaffPort.NurseIdentity safeGetNurseByUser(String userId) {
        if (staffPort == null || userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return staffPort.getNurseByUser(userId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private StaffPort.NurseBrief safeGetNurse(String nurseId) {
        if (staffPort == null || nurseId == null || nurseId.isBlank()) {
            return null;
        }
        try {
            return staffPort.getNurse(nurseId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private StaffPort.DoctorIdentity safeGetDoctorByUser(String userId) {
        if (staffPort == null || userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return staffPort.getDoctorByUser(userId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private StaffPort.DoctorBrief safeGetDoctor(String doctorId) {
        if (staffPort == null || doctorId == null || doctorId.isBlank()) {
            return null;
        }
        try {
            return staffPort.getDoctor(doctorId, null);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private StaffPort.DepartmentBrief safeGetDepartment(String departmentId) {
        if (staffPort == null || departmentId == null || departmentId.isBlank()) {
            return null;
        }
        try {
            return staffPort.getDepartment(departmentId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private List<WardView> safeListActiveWards() {
        if (wardConfigService == null) {
            return List.of();
        }
        try {
            List<WardView> wards = wardConfigService.listWards(null, "ACTIVE");
            return wards == null ? List.of() : wards;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record WardResolution(String scopeType, List<WardItem> wards) {
    }

    public record DepartmentItem(
            String departmentId,
            String departmentName,
            boolean primary,
            boolean outpatientEnabled
    ) {
    }

    public record WardItem(
            String wardId,
            String wardCode,
            String wardName,
            String location
    ) {
    }

    public record UserProfileView(
            String userId,
            String displayName,
            List<String> roles,
            String workstation,
            String accountStatus,
            String staffType,
            String staffId,
            String employeeNo,
            String title,
            String nurseType,
            String departmentId,
            String departmentName,
            String departmentCode,
            String specialty,
            List<String> specialtyTags,
            Boolean outpatientEnabled,
            List<DepartmentItem> departments,
            String wardScopeType,
            List<WardItem> wards
    ) {
    }
}
