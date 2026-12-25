package dev.fourparty.processor.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

class SchedulingConfigTest {

    @Test
    void aBusyPoolAnywhereInTheCausesIsAWarning() {
        assertThat(SchedulingConfig.poolBusy(new CannotGetJdbcConnectionException("busy")))
                .isTrue();
        assertThat(SchedulingConfig.poolBusy(new IllegalStateException(
                        "A send failed", new CannotCreateTransactionException("no connection"))))
                .isTrue();
    }

    @Test
    void anythingElseIsStillAnError() {
        assertThat(SchedulingConfig.poolBusy(new IllegalStateException("a bug")))
                .isFalse();
    }
}
