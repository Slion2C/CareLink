package com.carelink.inpatient.unit;

import com.carelink.inpatient.infrastructure.config.ActiveEncounterMigrationGuard;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * V17 迁移前预检：存量重复未出院必须在任何 DDL 前中止并给出患者清单，
 * 清理后可直接重跑（MySQL DDL 隐式提交下部分失败不可重跑的修复）。
 */
class ActiveEncounterMigrationGuardTest {

    private final ActiveEncounterMigrationGuard guard = new ActiveEncounterMigrationGuard();

    private Context context(Connection connection, String version) {
        MigrationInfo info = mock(MigrationInfo.class);
        when(info.getVersion()).thenReturn(MigrationVersion.fromVersion(version));
        Context context = mock(Context.class);
        when(context.getMigrationInfo()).thenReturn(info);
        when(context.getConnection()).thenReturn(connection);
        return context;
    }

    private Connection db(String name) throws Exception {
        Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE inpatient_encounter (id BIGINT PRIMARY KEY, patient_id BIGINT, status VARCHAR(32))");
        }
        return connection;
    }

    @Test
    void supportsOnlyBeforeV17() throws Exception {
        try (Connection connection = db("guard_supports")) {
            assertTrue(guard.supports(Event.BEFORE_EACH_MIGRATE, context(connection, "17")));
            assertFalse(guard.supports(Event.BEFORE_EACH_MIGRATE, context(connection, "16")));
            assertFalse(guard.supports(Event.AFTER_EACH_MIGRATE, context(connection, "17")));
        }
    }

    @Test
    void duplicateActiveEncountersAbortWithPatientList() throws Exception {
        try (Connection connection = db("guard_dup");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO inpatient_encounter VALUES "
                    + "(1, 777001, 'IN_HOSPITAL'), (2, 777001, 'PRE_ADMISSION'), (3, 777002, 'DISCHARGED')");
            FlywayException ex = assertThrows(FlywayException.class,
                    () -> guard.handle(Event.BEFORE_EACH_MIGRATE, context(connection, "17")));
            assertTrue(ex.getMessage().contains("777001 x2"), ex.getMessage());
        }
    }

    @Test
    void cleanDataPasses() throws Exception {
        try (Connection connection = db("guard_clean");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO inpatient_encounter VALUES "
                    + "(1, 777001, 'IN_HOSPITAL'), (2, 777001, 'DISCHARGED'), (3, 777002, 'PENDING_DISCHARGE')");
            assertDoesNotThrow(() -> guard.handle(Event.BEFORE_EACH_MIGRATE, context(connection, "17")));
        }
    }
}
