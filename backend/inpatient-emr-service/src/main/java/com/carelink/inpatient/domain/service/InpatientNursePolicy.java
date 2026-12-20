package com.carelink.inpatient.domain.service;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 住院护士准入：INPATIENT 与 BOTH 可以承担住院护理，仅门诊护士不可。
 */
@Component
public class InpatientNursePolicy {

    private final StaffPort staffPort;

    public InpatientNursePolicy(StaffPort staffPort) {
        this.staffPort = staffPort;
    }

    public StaffPort.NurseBrief requireEligibleInpatientNurse(String nurseId, String departmentId) {
        StaffPort.NurseBrief nurse = staffPort.getNurse(nurseId);
        if (!"ACTIVE".equals(nurse.status())) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士未启用");
        }
        if (departmentId != null && !departmentId.isBlank() && !departmentId.equals(nurse.departmentId())) {
            throw new DomainExceptions.AccessDeniedForResourceException("护士不属于该科室");
        }
        if (!inpatientCapable(nurse.nurseType())) {
            throw new DomainExceptions.AccessDeniedForResourceException("仅门诊护士不能承担住院护理");
        }
        return nurse;
    }

    public StaffPort.PortPage<StaffPort.NurseBrief> listEligibleNurses(String departmentId, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须满足 page>=1 且 1<=size<=100");
        }
        StaffPort.PortPage<StaffPort.NurseBrief> found = staffPort.listNurses(
                new StaffPort.NurseSearchQuery(departmentId, "INPATIENT", "ACTIVE", page, size));
        List<StaffPort.NurseBrief> items = found.items().stream()
                .filter(nurse -> inpatientCapable(nurse.nurseType()))
                .filter(nurse -> !"OUTPATIENT".equals(nurse.nurseType()))
                .toList();
        int removed = found.items().size() - items.size();
        long total = Math.max(items.size(), found.total() - removed);
        return new StaffPort.PortPage<>(items, found.page(), found.size(), total);
    }

    private static boolean inpatientCapable(String nurseType) {
        return "INPATIENT".equals(nurseType) || "BOTH".equals(nurseType);
    }
}
