package com.carelink.inpatient.infrastructure.integration.joint;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;

/**
 * 医生-日 DB 锁行（V22 {@code outpatient_doctor_day_lock}）：callNext /
 * callPatient / restoreSkipped 的「重载库状态 → 校验不变量 → 变更 → 落库」
 * 临界区跨实例互斥，防同医生两个 IN_PROGRESS、过号恢复撞 queueNo。
 *
 * <p>实现：独立事务内 INSERT IGNORE 锁行 + SELECT ... FOR UPDATE，
 * 临界区内的 JdbcTemplate 操作经 DataSourceUtils 参与同一事务连接，
 * 提交时释放行锁。临界区内不得做远程调用（R024 刷新/种子在锁外完成）。
 *
 * <p>降级语义与队列落库一致：无 JdbcTemplate（单测纯内存）或锁表未迁移
 * （V22 前旧库）时只靠适配器本地 lock + version CAS，不阻断门诊流程，
 * 探测到锁表缺失后记住并 warn 一次。临界区自身抛错（状态冲突等）原样
 * 上抛并回滚，不误判为锁不可用。
 */
final class JointQueueLockSupport {

    private static final Logger log = LoggerFactory.getLogger(JointQueueLockSupport.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private volatile boolean lockTableMissing;

    JointQueueLockSupport(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.transactions = jdbc == null || jdbc.getDataSource() == null ? null
                : new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    /**
     * 在医生-日锁行保护下执行临界区；锁不可用时降级直接执行（本地锁兜底）。
     * doctorId/visitDate 缺失时同样降级（调用方已校验必填，属防御）。
     */
    <T> T withDoctorDayLock(String doctorId, LocalDate visitDate, Supplier<T> criticalSection) {
        if (transactions == null || lockTableMissing || doctorId == null || visitDate == null) {
            return criticalSection.get();
        }
        // 锁行首次创建竞态：对方 INSERT 未提交时本方 INSERT IGNORE 无操作、
        // SELECT ... FOR UPDATE 查不到行（H2 不等待未提交行），重试至对方提交
        // 后再取锁，绝不因此降级无锁执行破坏不变量。
        for (int attempt = 0; ; attempt++) {
        boolean[] started = {false};
        try {
            return transactions.execute(status -> {
                acquire(doctorId, visitDate);
                started[0] = true;
                return criticalSection.get();
            });
        } catch (org.springframework.dao.EmptyResultDataAccessException ex) {
            if (started[0] || attempt >= 100) {
                throw ex;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw ex;
            }
        } catch (RuntimeException ex) {
            if (started[0]) {
                throw ex;
            }
            // 锁行获取失败（表未迁移/连接异常）：降级本地锁 + CAS，不阻断叫号。
            if (isMissingLockTable(ex)) {
                lockTableMissing = true;
                log.warn("医生-日锁表不存在（V22 未迁移），叫号临界区回落本地锁 + version CAS");
            } else {
                log.warn("医生-日锁行获取失败，叫号临界区回落本地锁 doctorId={} visitDate={}: {}",
                        doctorId, visitDate, ex.getMessage());
            }
            return criticalSection.get();
        }
        }
    }

    private void acquire(String doctorId, LocalDate visitDate) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT IGNORE INTO outpatient_doctor_day_lock (doctor_id, visit_date, updated_at) "
                        + "VALUES (?, ?, ?)",
                doctorId, java.sql.Date.valueOf(visitDate), now);
        jdbc.queryForObject(
                "SELECT doctor_id FROM outpatient_doctor_day_lock "
                        + "WHERE doctor_id = ? AND visit_date = ? FOR UPDATE",
                String.class, doctorId, java.sql.Date.valueOf(visitDate));
        jdbc.update("UPDATE outpatient_doctor_day_lock SET updated_at = ? "
                        + "WHERE doctor_id = ? AND visit_date = ?",
                now, doctorId, java.sql.Date.valueOf(visitDate));
    }

    private static boolean isMissingLockTable(RuntimeException ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            String message = String.valueOf(cause.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (message.contains("outpatient_doctor_day_lock")
                    && (message.contains("not found") || message.contains("doesn't exist")
                    || message.contains("unknown table") || message.contains("does not exist"))) {
                return true;
            }
        }
        return false;
    }
}
