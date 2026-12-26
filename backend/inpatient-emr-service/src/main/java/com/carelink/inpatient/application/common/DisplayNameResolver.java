package com.carelink.inpatient.application.common;

import com.carelink.inpatient.infrastructure.integration.port.PatientPort;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientAccessContext;
import com.carelink.inpatient.infrastructure.integration.port.PatientPort.PatientBatchItem;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 展示姓名解析：把医生/护士/患者/科室编号解析为姓名供前端展示（编号只作副行）。
 * 一律失败降级为 null（前端显示「姓名未记录」+ 编号副行），绝不因查名失败阻断列表/详情，
 * 也不把编号冒充姓名返回。
 */
@Component
public class DisplayNameResolver {

    private final StaffPort staffPort;
    private final PatientPort patientPort;

    public DisplayNameResolver(StaffPort staffPort, PatientPort patientPort) {
        this.staffPort = staffPort;
        this.patientPort = patientPort;
    }

    /** 批量医生姓名（COM-08 按 doctorIds 分片查询，与医生指派历史列表同口径）。 */
    public Map<String, String> doctorNames(Collection<String> doctorIds) {
        List<String> ids = distinct(doctorIds);
        Map<String, String> names = new HashMap<>();
        if (ids.isEmpty() || staffPort == null) {
            return names;
        }
        try {
            for (int offset = 0; offset < ids.size(); offset += 100) {
                List<String> chunk = ids.subList(offset, Math.min(offset + 100, ids.size()));
                StaffPort.PortPage<StaffPort.DoctorBrief> page = staffPort.searchDoctors(
                        new StaffPort.DoctorSearchQuery(List.copyOf(chunk), null, null, 1, chunk.size()));
                if (page == null || page.items() == null) {
                    continue;
                }
                for (StaffPort.DoctorBrief doctor : page.items()) {
                    if (doctor != null && doctor.doctorId() != null) {
                        names.put(doctor.doctorId(), blankToNull(doctor.doctorName()));
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // 查名失败保留已解析部分，其余前端以编号副行兜底。
        }
        return names;
    }

    public String doctorName(String doctorId) {
        if (doctorId == null || doctorId.isBlank()) {
            return null;
        }
        return doctorNames(List.of(doctorId.trim())).get(doctorId.trim());
    }

    /** 护士无批量接口，按去重编号逐个查询；单条失败只影响该护士。 */
    public Map<String, String> nurseNames(Collection<String> nurseIds) {
        Map<String, String> names = new HashMap<>();
        if (staffPort == null) {
            return names;
        }
        for (String id : distinct(nurseIds)) {
            try {
                StaffPort.NurseBrief nurse = staffPort.getNurse(id);
                names.put(id, nurse == null ? null : blankToNull(nurse.nurseName()));
            } catch (RuntimeException ignored) {
                names.put(id, null);
            }
        }
        return names;
    }

    public String nurseName(String nurseId) {
        if (nurseId == null || nurseId.isBlank()) {
            return null;
        }
        return nurseNames(List.of(nurseId.trim())).get(nurseId.trim());
    }

    /** 科室名称按去重编号逐个查询；单条失败只影响该科室。 */
    public Map<String, String> departmentNames(Collection<String> departmentIds) {
        Map<String, String> names = new HashMap<>();
        if (staffPort == null) {
            return names;
        }
        for (String id : distinct(departmentIds)) {
            try {
                StaffPort.DepartmentBrief department = staffPort.getDepartment(id);
                names.put(id, department == null ? null : blankToNull(department.departmentName()));
            } catch (RuntimeException ignored) {
                names.put(id, null);
            }
        }
        return names;
    }

    public String departmentName(String departmentId) {
        if (departmentId == null || departmentId.isBlank()) {
            return null;
        }
        return departmentNames(List.of(departmentId.trim())).get(departmentId.trim());
    }

    public String patientName(String patientId, PatientAccessContext access) {
        if (patientId == null || patientId.isBlank() || patientPort == null || access == null) {
            return null;
        }
        try {
            PatientPort.PatientBasic basic = patientPort.getPatientBasic(patientId.trim(), access);
            return basic == null ? null : blankToNull(basic.patientName());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 批量患者姓名：优先 COM-04 批量查询；整批失败（如个别患者越权）时逐个按各自
     * 访问上下文重试，能解析的照常返回，避免一人失败拖垮整页姓名。
     */
    public Map<String, String> patientNames(String purpose, List<PatientBatchItem> items) {
        Map<String, String> names = new HashMap<>();
        if (patientPort == null || items == null || items.isEmpty()) {
            return names;
        }
        List<PatientBatchItem> valid = items.stream()
                .filter(item -> item != null && item.patientId() != null && !item.patientId().isBlank())
                .toList();
        if (valid.isEmpty()) {
            return names;
        }
        try {
            List<PatientPort.PatientBasic> basics = patientPort.batchGetBasic(purpose, valid);
            if (basics != null) {
                for (PatientPort.PatientBasic basic : basics) {
                    if (basic != null && basic.patientId() != null) {
                        names.put(basic.patientId(), blankToNull(basic.patientName()));
                    }
                }
            }
            if (!names.isEmpty()) {
                return names;
            }
        } catch (RuntimeException ignored) {
            // 落到逐个查询。
        }
        for (PatientBatchItem item : valid) {
            if (names.containsKey(item.patientId())) {
                continue;
            }
            PatientAccessContext access;
            try {
                access = new PatientAccessContext(
                        purpose, item.applicationId(), item.encounterId(), item.registrationId());
            } catch (RuntimeException ignored) {
                continue;
            }
            names.put(item.patientId(), patientName(item.patientId(), access));
        }
        return names;
    }

    private static List<String> distinct(Collection<String> ids) {
        Set<String> seen = new LinkedHashSet<>();
        if (ids != null) {
            for (String id : ids) {
                if (id != null && !id.isBlank()) {
                    seen.add(id.trim());
                }
            }
        }
        return new ArrayList<>(seen);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
