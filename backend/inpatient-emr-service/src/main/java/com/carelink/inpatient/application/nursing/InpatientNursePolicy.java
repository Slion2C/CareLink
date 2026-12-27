package com.carelink.inpatient.application.nursing;

import com.carelink.inpatient.application.port.StaffPort;
import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.service.NurseEligibilityRules;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 住院护士准入编排：经 StaffPort 取数，准入判定委托 domain 纯规则
 * NurseEligibilityRules（INPATIENT 与 BOTH 可承担住院护理，仅门诊护士不可）。
 */
@Component
public class InpatientNursePolicy {

    private final StaffPort staffPort;

    public InpatientNursePolicy(StaffPort staffPort) {
        this.staffPort = staffPort;
    }

    public StaffPort.NurseBrief requireEligibleInpatientNurse(String nurseId, String departmentId) {
        StaffPort.NurseBrief nurse = staffPort.getNurse(nurseId);
        NurseEligibilityRules.requireEligible(nurse.status(), nurse.departmentId(), nurse.nurseType(), departmentId);
        return nurse;
    }

    public StaffPort.PortPage<StaffPort.NurseBrief> listEligibleNurses(String departmentId, int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new DomainExceptions.ValidationException("分页参数必须满足 page>=1 且 1<=size<=100");
        }
        StaffPort.PortPage<StaffPort.NurseBrief> found = staffPort.listNurses(
                new StaffPort.NurseSearchQuery(departmentId, "INPATIENT", "ACTIVE", page, size));
        List<StaffPort.NurseBrief> items = found.items().stream()
                .filter(nurse -> NurseEligibilityRules.inpatientCapable(nurse.nurseType()))
                .filter(nurse -> !"OUTPATIENT".equals(nurse.nurseType()))
                .toList();
        int removed = found.items().size() - items.size();
        long total = Math.max(items.size(), found.total() - removed);
        return new StaffPort.PortPage<>(items, found.page(), found.size(), total);
    }
}
