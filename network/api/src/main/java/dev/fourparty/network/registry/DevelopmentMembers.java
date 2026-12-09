package dev.fourparty.network.registry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Development members (C1 design): the neobank as issuer {@code cais} with BIN 489537, and a stub
 * acquirer until the processor registers in PR1. Upserts, so restarting is harmless.
 */
@Component
@ConditionalOnProperty(name = "network.bootstrap.enabled", havingValue = "true")
public class DevelopmentMembers implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevelopmentMembers.class);

    @ConfigurationProperties("network.bootstrap")
    public record Properties(
            boolean enabled,
            String issuerEndpoint,
            String issuerOutboundKey,
            String issuerInboundKey,
            String acquirerKey,
            boolean acquirerDisputes) {
        @Override
        public String toString() {
            return "Properties[" + enabled + ", " + issuerEndpoint + ", key <hidden>]";
        }
    }

    private final RegistryService registry;
    private final Properties properties;

    public DevelopmentMembers(RegistryService registry, Properties properties) {
        this.registry = registry;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        registry.put(
                "cais",
                new RegistryService.PutMember(
                        "Cais", "ISSUER", properties.issuerEndpoint(), properties.issuerOutboundKey()));
        registry.putBin("cais", "489537");
        registry.put("stub-acquirer", new RegistryService.PutMember("Stub acquirer", "ACQUIRER", null, null));
        // A known development key instead of the generated one, so local tools can use it (never logged).
        registry.setMemberKey("stub-acquirer", properties.acquirerKey());
        registry.setMemberKey("cais", properties.issuerInboundKey());
        registry.setDisputesEnabled("stub-acquirer", properties.acquirerDisputes());
        log.info("Development members ready: cais (BIN 489537), stub-acquirer");
    }
}
