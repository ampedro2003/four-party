package dev.fourparty.processor.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Scheduled work (the outboxes, the sweepers) that finds every database connection busy for longer than
 * the pool waits (1 s, ADR 0044) simply runs again next time: what it claimed comes back when its lease
 * lapses. That is a warning, not an error with a stack trace on every run of a busy minute (PL6c).
 */
@Configuration
public class SchedulingConfig {

    private static final Logger log = LoggerFactory.getLogger(SchedulingConfig.class);

    @Bean
    ThreadPoolTaskSchedulerCustomizer poolBusyIsAWarning() {
        return scheduler -> scheduler.setErrorHandler(SchedulingConfig::handle);
    }

    static void handle(Throwable error) {
        if (poolBusy(error)) {
            log.warn("Scheduled work found no free database connection; it runs again next time");
            return;
        }
        log.error("Unexpected error occurred in scheduled task", error);
    }

    static boolean poolBusy(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof CannotGetJdbcConnectionException
                    || cause instanceof CannotCreateTransactionException) {
                return true;
            }
        }
        return false;
    }
}
