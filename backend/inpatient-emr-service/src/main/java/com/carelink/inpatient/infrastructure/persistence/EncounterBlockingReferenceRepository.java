package com.carelink.inpatient.infrastructure.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class EncounterBlockingReferenceRepository {

    private static final List<String> BLOCKING_TABLES = List.of(
            "inpatient_order", "execution_task", "inpatient_charge_item", "emr_record");

    private final JdbcTemplate jdbcTemplate;

    public EncounterBlockingReferenceRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public int countBlockingReferences(long encounterId) {
        for (String table : BLOCKING_TABLES) {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE encounter_id = ?",
                    Integer.class,
                    encounterId
            );
            if (count != null && count > 0) {
                return count;
            }
        }
        return 0;
    }
}
