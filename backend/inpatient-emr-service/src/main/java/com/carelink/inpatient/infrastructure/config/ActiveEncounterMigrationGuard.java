package com.carelink.inpatient.infrastructure.config;

import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * V17 迁移前预检：存量若已有同患者多条未出院记录，V17 的
 * {@code uk_encounter_active_patient} 唯一键必然冲突。MySQL DDL 隐式提交，
 * 若等唯一键语句才失败，V17 前半段 DDL 已落库，清理重复记录后重跑会再撞
 * Duplicate column，恢复路径被堵死（2026-12-27 MySQL 8 实测）。
 *
 * <p>本回调在 V17 执行前（任何 DDL 之前）查重复未出院患者，命中即以
 * 明确清单中止迁移：人工核对清理重复在院记录后直接重启即可重跑，
 * 无需回滚部分 DDL。不改 V17 脚本本身，已迁移库 checksum 不受影响。</p>
 */
@Component
public class ActiveEncounterMigrationGuard implements Callback {

    private static final String DUPLICATE_SQL =
            "SELECT patient_id, COUNT(*) AS c FROM inpatient_encounter "
                    + "WHERE status IN ('PRE_ADMISSION', 'IN_HOSPITAL', 'PENDING_DISCHARGE') "
                    + "GROUP BY patient_id HAVING COUNT(*) > 1 ORDER BY patient_id LIMIT 20";

    @Override
    public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_EACH_MIGRATE
                && context.getMigrationInfo() != null
                && context.getMigrationInfo().getVersion() != null
                && "17".equals(context.getMigrationInfo().getVersion().getVersion());
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
        return false;
    }

    @Override
    public void handle(Event event, Context context) {
        List<String> duplicates = findDuplicates(context.getConnection());
        if (!duplicates.isEmpty()) {
            throw new FlywayException(
                    "V17 迁移中止：存量存在同患者多条未出院记录，唯一键 uk_encounter_active_patient 无法建立。"
                            + "重复患者（patient_id x 条数）：" + String.join(", ", duplicates)
                            + "。请人工核对并清理重复在院记录（保留真实在院一条，其余按业务口径出院/取消）后重启，"
                            + "迁移尚未执行任何 DDL，可直接重跑。");
        }
    }

    @Override
    public String getCallbackName() {
        return "active-encounter-migration-guard";
    }

    private List<String> findDuplicates(Connection connection) {
        List<String> duplicates = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(DUPLICATE_SQL);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                duplicates.add(rs.getLong("patient_id") + " x" + rs.getLong("c"));
            }
        } catch (SQLException ex) {
            // 全新库同轮迁移时 inpatient_encounter 由 V1 建立、此处必存在；
            // 表不存在等异常不阻断迁移，交由 V17 本身报错暴露。
            return List.of();
        }
        return duplicates;
    }
}
