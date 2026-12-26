package com.carelink.inpatient.infrastructure.config;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.time.LocalDateTime;
/**
 * 本地演示全模块业务场景种子：
 * 仅在 demo-auth-enabled + seed.enabled + local-stub 装配，由 DemoMockScenarioRunner 在启动与重置时调用。
 * 所有演示行均按业务自然键幂等 upsert，重置时覆盖回基线字段且不物理删除用户新建的数据。
 */
@Component
@ConditionalOnProperty(name = "carelink.security.demo-auth-enabled", havingValue = "true")
@ConditionalOnExpression("'${carelink.seed.enabled:false}' == 'true' and '${carelink.integration.mode:local-stub}' == 'local-stub'")
public class DemoFullScenarioSeeder {
    private final DemoSeedSqlSupport support;
    private final DemoInpatientBaseSeeder inpatientBaseSeeder;
    private final DemoOrderAndChargeSeeder orderAndChargeSeeder;
    private final DemoEmrAndOutpatientSeeder emrAndOutpatientSeeder;
    public DemoFullScenarioSeeder(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.support = new DemoSeedSqlSupport(jdbc, objectMapper);
        this.inpatientBaseSeeder = new DemoInpatientBaseSeeder(support);
        this.orderAndChargeSeeder = new DemoOrderAndChargeSeeder(support);
        this.emrAndOutpatientSeeder = new DemoEmrAndOutpatientSeeder(support);
    }
    @Transactional
    public void seedAll() {
        LocalDateTime now = DemoSeedSqlSupport.nowUtc();
        LocalDate today = DemoSeedSqlSupport.today();
        Long wardId = support.queryId("SELECT id FROM ward WHERE ward_code = ?", "W01");
        if (wardId == null) {
            return;
        }
        inpatientBaseSeeder.seedRooms(wardId, now);
        inpatientBaseSeeder.seedAllergyBaseline(now);
        inpatientBaseSeeder.seedApplicationsEncountersBedsAndAssignments(wardId, today, now);
        inpatientBaseSeeder.seedDoctorAssignments(now);
        orderAndChargeSeeder.seedOrders(today, now);
        orderAndChargeSeeder.seedCriticalValues(now);
        orderAndChargeSeeder.seedDischargeAndCharges(today, now);
        emrAndOutpatientSeeder.seedEmrSamples(today, now);
        emrAndOutpatientSeeder.seedCopdEmrSamples(today, now);
        emrAndOutpatientSeeder.seedConfigAndRag(wardId, now);
        orderAndChargeSeeder.seedExtraNursingTasks(today, now);
        emrAndOutpatientSeeder.seedOutpatientExtras(today, now);
        inpatientBaseSeeder.reconcileBedOccupancy(now);
    }
}
