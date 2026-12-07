package dev.fourparty.processor;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** The processor (acquirer): merchants and API keys (PR1), payments (PR2), terminal (PR3). */
@SpringBootApplication
@ConfigurationPropertiesScan // binds every @ConfigurationProperties record (processor.*)
public class ProcessorApplication {

    public static void main(String[] args) {
        SpringApplication.run(ProcessorApplication.class, args);
    }
}
