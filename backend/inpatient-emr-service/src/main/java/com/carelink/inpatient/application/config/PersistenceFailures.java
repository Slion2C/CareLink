package com.carelink.inpatient.application.config;

import com.carelink.inpatient.domain.exception.DomainExceptions;
import org.springframework.dao.DuplicateKeyException;

import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 唯一索引冲突统一成 409/50005。乐观锁更新 0 行统一成 409/50007。
 */
public final class PersistenceFailures {

    public static final String VERSION_CONFLICT_MESSAGE = "资源已被并发修改，请刷新后重试";

    private PersistenceFailures() {
    }

    public static void run(Runnable action, String duplicateMessage) {
        call(() -> {
            action.run();
            return null;
        }, duplicateMessage);
    }

    public static <T> T call(Supplier<T> action, String duplicateMessage) {
        try {
            return action.get();
        } catch (RuntimeException ex) {
            if (isDuplicate(ex)) {
                throw new DomainExceptions.StateConflictException(duplicateMessage);
            }
            throw ex;
        }
    }

    public static int insert(IntSupplier action, String duplicateMessage) {
        return call(action::getAsInt, duplicateMessage);
    }

    public static int update(IntSupplier action, String duplicateMessage) {
        int rows = call(action::getAsInt, duplicateMessage);
        if (rows != 1) {
            throw DomainExceptions.ConcurrencyConflictException.versionConflict(VERSION_CONFLICT_MESSAGE);
        }
        return rows;
    }

    static boolean isDuplicate(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            String text = current.getMessage();
            if (text != null) {
                String lower = text.toLowerCase();
                if (lower.contains("duplicate") || lower.contains("unique index") || text.contains("23505")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }
}
