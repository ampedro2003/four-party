package dev.fourparty.network;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** The card network: member registry (C1), authorization routing (C2), clearing and settlement (C3, C4). */
@SpringBootApplication
@ConfigurationPropertiesScan // binds every @ConfigurationProperties record (network.*)
@EnableScheduling // the reversal outbox worker (ADR 0023)
public class NetworkApplication {

    public static void main(String[] args) {
        SpringApplication.run(NetworkApplication.class, args);
    }
}
