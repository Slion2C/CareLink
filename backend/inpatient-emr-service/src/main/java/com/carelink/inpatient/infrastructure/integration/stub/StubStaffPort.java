package com.carelink.inpatient.infrastructure.integration.stub;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.application.port.StaffPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本地医护桩。userId、doctorId、nurseId 使用不同编号。住院护士筛选包含 BOTH，排除 OUTPATIENT。
 */
@Component
@ConditionalOnProperty(name = "carelink.integration.mode", havingValue = "local-stub", matchIfMissing = true)
public class StubStaffPort implements StaffPort {

    private static final String DEPT = "D01";
    private static final List<DepartmentBrief> DEPARTMENTS = List.of(
            new DepartmentBrief("D01", "CARD", "心内科", null, "ENABLED"),
            new DepartmentBrief("1001", "CARD-IP", "心内科", null, "ENABLED"),
            new DepartmentBrief("1002", "RESP-IP", "呼吸内科", null, "ENABLED"),
            new DepartmentBrief("1003", "LAB", "检验科", null, "ENABLED"),
            new DepartmentBrief("1004", "PHARM", "药房", null, "ENABLED")
    );
    /** 演示账号角色：3001 为 DOCTOR+EXAM_DOCTOR 兼岗，3005/3006 为纯检查医生/纯药师。 */
    private static final Map<String, Set<String>> DOCTOR_ROLES = Map.of(
            "DOC-01", Set.of("DOCTOR", "ATTENDING"),
            "3001", Set.of("DOCTOR", "EXAM_DOCTOR", "RESIDENT"),
            "3002", Set.of("DOCTOR", "RESIDENT"),
            "3003", Set.of("DOCTOR", "ATTENDING"),
            "3004", Set.of("DOCTOR", "CHIEF"),
            "3005", Set.of("EXAM_DOCTOR"),
            "3006", Set.of("PHARMACIST")
    );
    private static final Set<String> DOCTOR_3001_DEPARTMENTS = Set.of("1001", "1002");
    private final List<NurseBrief> nurses = List.of(
            nurse("N-INP", "U-NURSE-INP", "INPATIENT"),
            nurse("N-BOTH", "U-NURSE-BOTH", "BOTH"),
            nurse("N-OUT", "U-NURSE-OUT", "OUTPATIENT"),
            numericNurse("4010", "90006", "吴秀英", "HEAD_NURSE", "INPATIENT"),
            numericNurse("4011", "90005", "周丽娟", "NURSE", "INPATIENT"),
            numericNurse("4012", "2012", "住院护士", "NURSE", "BOTH"),
            numericNurse("4013", "2013", "门诊护士", "NURSE", "OUTPATIENT")
    );

    @Override
    public UserBrief getUser(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new DomainExceptions.ValidationException("用户编号不能为空");
        }
        return switch (userId) {
            case "U-DOC-01" -> new UserBrief(userId, "王医生", "ACTIVE");
            case "U-NURSE-INP" -> new UserBrief(userId, "李护士", "ACTIVE");
            case "U-NURSE-BOTH" -> new UserBrief(userId, "赵护士", "ACTIVE");
            case "U-NURSE-OUT" -> new UserBrief(userId, "门诊护士", "ACTIVE");
            case "2001" -> new UserBrief(userId, "王建军", "ACTIVE");
            case "2002" -> new UserBrief(userId, "李晓梅", "ACTIVE");
            case "2003" -> new UserBrief(userId, "张志强", "ACTIVE");
            case "2004" -> new UserBrief(userId, "刘国栋", "ACTIVE");
            case "2005" -> new UserBrief(userId, "陈慧", "ACTIVE");
            case "2006" -> new UserBrief(userId, "赵敏", "ACTIVE");
            case "2010" -> new UserBrief(userId, "吴秀英", "ACTIVE");
            case "2011" -> new UserBrief(userId, "周丽娟", "ACTIVE");
            case "2012" -> new UserBrief(userId, "住院护士", "ACTIVE");
            case "2013" -> new UserBrief(userId, "门诊护士", "ACTIVE");
            case "90001" -> new UserBrief(userId, "陈国强", "ACTIVE");
            case "90002" -> new UserBrief(userId, "王建军", "ACTIVE");
            case "90003" -> new UserBrief(userId, "张志强", "ACTIVE");
            case "90004" -> new UserBrief(userId, "刘国栋", "ACTIVE");
            case "90005" -> new UserBrief(userId, "周丽娟", "ACTIVE");
            case "90006" -> new UserBrief(userId, "吴秀英", "ACTIVE");
            case "90007" -> new UserBrief(userId, "郑海峰", "ACTIVE");
            default -> throw new DomainExceptions.ResourceNotFoundException("用户不存在: " + userId);
        };
    }

    @Override
    public List<DepartmentBrief> listDepartments(Boolean enabled, String keyword) {
        if (Boolean.FALSE.equals(enabled)) {
            return List.of();
        }
        return DEPARTMENTS.stream()
                .filter(department -> keyword == null || keyword.isBlank()
                        || department.departmentName().contains(keyword)
                        || department.departmentCode().contains(keyword))
                .toList();
    }

    @Override
    public DepartmentBrief getDepartment(String departmentId) {
        return DEPARTMENTS.stream()
                .filter(department -> department.departmentId().equals(departmentId))
                .findFirst()
                .orElseThrow(() -> new DomainExceptions.ResourceNotFoundException("科室不存在: " + departmentId));
    }

    @Override
    public DoctorBrief getDoctor(String doctorId, String departmentId, String roleCode, Boolean outpatientOnly) {
        DoctorBrief doctor = allDoctors().stream()
                .filter(item -> item.doctorId().equals(doctorId))
                .findFirst()
                .orElseThrow(() -> new DomainExceptions.ResourceNotFoundException("医生不存在: " + doctorId));
        if (roleCode != null && !roleCode.isBlank()
                && !DOCTOR_ROLES.getOrDefault(doctorId, Set.of()).contains(roleCode.trim())) {
            throw new DomainExceptions.ResourceNotFoundException("医生不具备角色: " + roleCode);
        }
        boolean hasDepartment = departmentId == null || departmentId.isBlank()
                || doctor.departments().stream().anyMatch(d -> departmentId.equals(d.departmentId()));
        if (!hasDepartment) {
            throw new DomainExceptions.AccessDeniedForResourceException("医生未授权该科室");
        }
        if (Boolean.TRUE.equals(outpatientOnly)) {
            boolean eligible = DOCTOR_ROLES.getOrDefault(doctorId, Set.of()).contains("DOCTOR")
                    && doctor.departments().stream().anyMatch(d -> d.outpatientEnabled()
                            && (departmentId == null || departmentId.isBlank()
                                    || departmentId.equals(d.departmentId())));
            if (!eligible) {
                throw new DomainExceptions.ResourceNotFoundException("医生在该科室没有门诊接诊资格");
            }
            // 与 COM-07 一致：outpatientOnly 时只返回匹配的门诊科室。
            List<DoctorDepartment> matched = doctor.departments().stream()
                    .filter(DoctorDepartment::outpatientEnabled)
                    .filter(d -> departmentId == null || departmentId.isBlank()
                            || departmentId.equals(d.departmentId()))
                    .toList();
            return copyWithDepartments(doctor, matched);
        }
        if (departmentId != null && !departmentId.isBlank()) {
            return copyWithDepartments(doctor, doctor.departments().stream()
                    .filter(d -> departmentId.equals(d.departmentId())).toList());
        }
        return doctor;
    }

    @Override
    public PortPage<DoctorBrief> searchDoctors(DoctorSearchQuery query) {
        DoctorSearchQuery safe = query == null
                ? new DoctorSearchQuery(null, null, null, 1, 20)
                : query;
        List<DoctorBrief> matched = allDoctors().stream()
                .filter(doctor -> safe.doctorIds() == null || safe.doctorIds().isEmpty()
                        || safe.doctorIds().contains(doctor.doctorId()))
                .filter(doctor -> departmentMatches(safe.departmentIds(), doctor))
                .filter(doctor -> enabledMatches(safe.enabled(), doctor))
                .filter(doctor -> safe.roleCode() == null || safe.roleCode().isBlank()
                        || DOCTOR_ROLES.getOrDefault(doctor.doctorId(), Set.of()).contains(safe.roleCode().trim()))
                .filter(doctor -> !Boolean.TRUE.equals(safe.outpatientOnly()) || outpatientMatches(safe, doctor))
                .map(doctor -> trimDepartments(safe, doctor))
                .toList();
        int page = safe.page() == null || safe.page() < 1 ? 1 : safe.page();
        int size = safe.size() == null || safe.size() < 1 ? 20 : Math.min(safe.size(), 100);
        int from = (page - 1) * size;
        List<DoctorBrief> pageItems = from >= matched.size()
                ? List.of()
                : matched.subList(from, Math.min(from + size, matched.size()));
        return new PortPage<>(pageItems, page, size, matched.size());
    }

    @Override
    public DoctorIdentity getDoctorByUser(String userId) {
        if ("U-DOC-01".equals(userId)) {
            return new DoctorIdentity("DOC-01", "ACTIVE");
        }
        if ("2001".equals(userId)) {
            return new DoctorIdentity("3001", "ACTIVE");
        }
        if ("2002".equals(userId)) {
            return new DoctorIdentity("3002", "ACTIVE");
        }
        if ("2003".equals(userId)) {
            return new DoctorIdentity("3003", "ACTIVE");
        }
        if ("2004".equals(userId) || "90004".equals(userId)) {
            return new DoctorIdentity("3004", "ACTIVE");
        }
        if ("90002".equals(userId)) {
            return new DoctorIdentity("3001", "ACTIVE");
        }
        if ("90003".equals(userId)) {
            return new DoctorIdentity("3003", "ACTIVE");
        }
        if ("2005".equals(userId)) {
            return new DoctorIdentity("3005", "ACTIVE");
        }
        if ("2006".equals(userId)) {
            return new DoctorIdentity("3006", "ACTIVE");
        }
        throw new DomainExceptions.ResourceNotFoundException("该账号没有医生档案: " + userId);
    }

    @Override
    public NurseBrief getNurse(String nurseId) {
        return nurses.stream()
                .filter(nurse -> nurse.nurseId().equals(nurseId))
                .findFirst()
                .orElseThrow(() -> new DomainExceptions.ResourceNotFoundException("护士不存在: " + nurseId));
    }

    @Override
    public PortPage<NurseBrief> listNurses(NurseSearchQuery query) {
        NurseSearchQuery safe = query == null ? new NurseSearchQuery(null, null, null, 1, 20) : query;
        List<NurseBrief> matched = nurses.stream()
                .filter(nurse -> safe.departmentId() == null || safe.departmentId().isBlank()
                        || safe.departmentId().equals(nurse.departmentId()))
                .filter(nurse -> safe.status() == null || safe.status().isBlank() || safe.status().equals(nurse.status()))
                .filter(nurse -> matchesNurseType(safe.nurseType(), nurse.nurseType()))
                .toList();
        int page = safe.page() == null || safe.page() < 1 ? 1 : safe.page();
        int size = safe.size() == null || safe.size() < 1 ? 20 : Math.min(safe.size(), 100);
        int from = (page - 1) * size;
        List<NurseBrief> pageItems = from >= matched.size()
                ? List.of()
                : matched.subList(from, Math.min(from + size, matched.size()));
        return new PortPage<>(pageItems, page, size, matched.size());
    }

    @Override
    public NurseIdentity getNurseByUser(String userId) {
        // 目录 userId 已与演示账号对齐（4011↔90005、4010↔90006）；旧账号 2011/2010 保留别名兼容
        String effectiveUserId = switch (userId == null ? "" : userId) {
            case "2011" -> "90005";
            case "2010" -> "90006";
            default -> userId;
        };
        NurseBrief nurse = nurses.stream()
                .filter(item -> item.userId().equals(effectiveUserId))
                .findFirst()
                .orElseThrow(() -> new DomainExceptions.ResourceNotFoundException("该账号没有护士档案: " + userId));
        return new NurseIdentity(nurse.nurseId(), nurse.departmentId(), nurse.nurseType(), nurse.status());
    }

    private static boolean matchesNurseType(String requested, String actual) {
        if (requested == null || requested.isBlank()) {
            return true;
        }
        if ("INPATIENT".equals(requested)) {
            return "INPATIENT".equals(actual) || "BOTH".equals(actual);
        }
        return requested.equals(actual);
    }

    private static NurseBrief nurse(String nurseId, String userId, String nurseType) {
        return new NurseBrief(nurseId, userId, "EMP-" + nurseId, nurseId, DEPT, "心内科", nurseType, "NURSE", "ACTIVE");
    }

    private static DoctorBrief copyWithDepartments(DoctorBrief doctor, List<DoctorDepartment> departments) {
        return new DoctorBrief(doctor.doctorId(), doctor.doctorName(), doctor.title(), doctor.specialty(),
                doctor.specialtyTags(), doctor.status(), departments, doctor.userId(), doctor.employeeNo());
    }

    private static boolean outpatientMatches(DoctorSearchQuery query, DoctorBrief doctor) {
        return DOCTOR_ROLES.getOrDefault(doctor.doctorId(), Set.of()).contains("DOCTOR")
                && doctor.departments().stream().anyMatch(d -> d.outpatientEnabled()
                        && (query.departmentIds() == null || query.departmentIds().isEmpty()
                                || query.departmentIds().contains(d.departmentId())));
    }

    private static DoctorBrief trimDepartments(DoctorSearchQuery query, DoctorBrief doctor) {
        List<DoctorDepartment> matched = doctor.departments().stream()
                .filter(d -> query.departmentIds() == null || query.departmentIds().isEmpty()
                        || query.departmentIds().contains(d.departmentId()))
                .filter(d -> !Boolean.TRUE.equals(query.outpatientOnly()) || d.outpatientEnabled())
                .toList();
        return matched.equals(doctor.departments()) ? doctor : copyWithDepartments(doctor, matched);
    }

    private static boolean departmentMatches(List<String> departmentIds, DoctorBrief doctor) {
        if (departmentIds == null || departmentIds.isEmpty()) {
            return true;
        }
        if (doctor.departments() == null) {
            return false;
        }
        for (DoctorDepartment department : doctor.departments()) {
            if (departmentIds.contains(department.departmentId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean enabledMatches(Boolean enabled, DoctorBrief doctor) {
        if (enabled == null) {
            return true;
        }
        return enabled == "ACTIVE".equals(doctor.status());
    }

    private static List<DoctorBrief> allDoctors() {
        return List.of(doctor(), doctor3001(), doctor3002(), doctor3003(), doctor3004(), doctor3005(), doctor3006());
    }

    private static NurseBrief numericNurse(
            String nurseId,
            String userId,
            String nurseName,
            String title,
            String nurseType
    ) {
        return new NurseBrief(nurseId, userId, "EMP-" + nurseId, nurseName, "1001", "心内科", nurseType, title, "ACTIVE");
    }

    private static DoctorBrief doctor() {
        return new DoctorBrief(
                "DOC-01", "王医生", "ATTENDING", "心血管", List.of("心内"), "ACTIVE",
                List.of(new DoctorDepartment(DEPT, "心内科", true, true)),
                "U-DOC-01", "EMP-DOC-01"
        );
    }

    private static DoctorBrief doctor3001() {
        return new DoctorBrief(
                "3001", "王建军", "RESIDENT", "心血管", List.of("心内"), "ACTIVE",
                List.of(new DoctorDepartment("1001", "心内科", true, true), new DoctorDepartment("1002", "呼吸内科", false, false), new DoctorDepartment("1003", "检验科", false, false)),
                "2001", "EMP-3001"
        );
    }

    private static DoctorBrief doctor3002() {
        return new DoctorBrief(
                "3002", "李晓梅", "RESIDENT", "呼吸", List.of("呼吸"), "ACTIVE",
                List.of(new DoctorDepartment("1002", "呼吸内科", true, true)),
                "2002", "EMP-3002"
        );
    }

    private static DoctorBrief doctor3003() {
        return new DoctorBrief(
                "3003", "张志强", "ATTENDING", "心血管", List.of("心内", "冠脉"), "ACTIVE",
                List.of(new DoctorDepartment("1001", "心内科", true, true)),
                "2003", "EMP-3003"
        );
    }

    private static DoctorBrief doctor3004() {
        return new DoctorBrief(
                "3004", "刘国栋", "CHIEF", "心血管", List.of("心内", "危重"), "ACTIVE",
                List.of(new DoctorDepartment("1001", "心内科", true, true)),
                "2004", "EMP-3004"
        );
    }

    private static DoctorBrief doctor3005() {
        return new DoctorBrief(
                "3005", "陈慧", "EXAM_DOCTOR", "检验", List.of("检验"), "ACTIVE",
                List.of(new DoctorDepartment("1003", "检验科", true, false)),
                "2005", "EMP-3005"
        );
    }

    private static DoctorBrief doctor3006() {
        return new DoctorBrief(
                "3006", "赵敏", "PHARMACIST", "药学", List.of("药房"), "ACTIVE",
                List.of(new DoctorDepartment("1004", "药房", true, false)),
                "2006", "EMP-3006"
        );
    }
}
