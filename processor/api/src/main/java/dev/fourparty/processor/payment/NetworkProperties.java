package dev.fourparty.processor.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code processor.network.*}: where the card network is and how long to wait for it (PR2 design). */
@ConfigurationProperties("processor.network")
public record NetworkProperties(
        String url,
        String key,
        Duration timeout,
        Duration clearingTimeout,
        boolean outboxSchedulerEnabled,
        Duration outboxInterval) {

    @Override
    public String toString() {
        return "NetworkProperties[" + url + ", key <hidden>, " + timeout + "]";
    }
}
