package dev.fourparty.neobank;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** The neobank (card issuer) backend. See neobank/CLAUDE.md and docs/design/N1-accounts-and-ledger.md. */
@SpringBootApplication
public class NeobankApplication {

    public static void main(String[] args) {
        SpringApplication.run(NeobankApplication.class, args);
    }
}
