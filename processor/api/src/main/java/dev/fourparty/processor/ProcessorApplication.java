package dev.fourparty.processor;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** The processor (acquirer): merchants and API keys (PR1), payments (PR2), terminal (PR3). */
@SpringBootApplication
@ConfigurationPropertiesScan // binds every @ConfigurationProperties record (processor.*)
@EnableScheduling // the network reversal outbox worker (ADR 0025)
public class ProcessorApplication {

    public static void main(String[] args) {
        SpringApplication.run(ProcessorApplication.class, args);
    }
}
