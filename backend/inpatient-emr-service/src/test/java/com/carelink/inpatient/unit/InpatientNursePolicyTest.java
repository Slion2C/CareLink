package com.carelink.inpatient.unit;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import com.carelink.inpatient.domain.exception.ErrorCode;
import com.carelink.inpatient.domain.service.InpatientNursePolicy;
import com.carelink.inpatient.infrastructure.integration.port.StaffPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 住院护士名单的分页边界，以及上游混入门诊护士时的总数扣减。
 */
class InpatientNursePolicyTest {

    @Test
    @DisplayName("page 小于 1 或 size 超出 1..100 时返回 400/50001，且不访问护士目录")
    void rejectsPageAndSizeOutsideRange() {
        CountingStaffPort port = new CountingStaffPort(List.of(), 0);
        InpatientNursePolicy policy = new InpatientNursePolicy(port);
        assertThatThrownBy(() -> policy.listEligibleNurses("1001", 0, 20))
                .isInstanceOf(DomainExceptions.ValidationException.class)
                .extracting(ex -> ((DomainExceptions.ValidationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_PARAMETER);
        assertThatThrownBy(() -> policy.listEligibleNurses("1001", 1, 0))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThatThrownBy(() -> policy.listEligibleNurses("1001", 1, 101))
                .isInstanceOf(DomainExceptions.ValidationException.class);
        assertThat(port.calls).isZero();
    }

    @Test
    @DisplayName("上游页内混入门诊护士时，总数按滤掉的条数扣减")
    void subtractsFilteredOutpatientFromTotal() {
        CountingStaffPort port = new CountingStaffPort(List.of(
                nurse("1", "INPATIENT"),
                nurse("2", "OUTPATIENT"),
                nurse("3", "BOTH")
        ), 10);
        InpatientNursePolicy policy = new InpatientNursePolicy(port);
        StaffPort.PortPage<StaffPort.NurseBrief> page = policy.listEligibleNurses("1001", 1, 20);
        assertThat(page.items()).extracting(StaffPort.NurseBrief::nurseType).containsExactly("INPATIENT", "BOTH");
        assertThat(page.total()).isEqualTo(9);
        assertThat(port.calls).isEqualTo(1);
    }

    private static StaffPort.NurseBrief nurse(String id, String nurseType) {
        return new StaffPort.NurseBrief(id, "U-" + id, "E-" + id, "护士" + id, "1001", "心内科", nurseType, "NURSE", "ACTIVE");
    }

    private static final class CountingStaffPort implements StaffPort {
        private final List<NurseBrief> items;
        private final long total;
        private int calls;

        private CountingStaffPort(List<NurseBrief> items, long total) {
            this.items = items;
            this.total = total;
        }

        @Override
        public PortPage<NurseBrief> listNurses(NurseSearchQuery query) {
            calls++;
            return new PortPage<>(items, query.page(), query.size(), total);
        }

        @Override
        public UserBrief getUser(String userId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<DepartmentBrief> listDepartments(Boolean enabled, String keyword) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DepartmentBrief getDepartment(String departmentId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DoctorBrief getDoctor(String doctorId, String departmentId, String roleCode, Boolean outpatientOnly) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PortPage<DoctorBrief> searchDoctors(DoctorSearchQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DoctorIdentity getDoctorByUser(String userId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public NurseBrief getNurse(String nurseId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public NurseIdentity getNurseByUser(String userId) {
            throw new UnsupportedOperationException();
        }
    }
}
