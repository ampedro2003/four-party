package dev.fourparty.processor.merchant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * The development merchant (PR1 design): Coffee Corner, with a known key named {@code till} for the
 * demo merchant (D1). Upserts, so restarting is harmless.
 */
@Component
@ConditionalOnProperty(name = "processor.bootstrap.enabled", havingValue = "true")
public class DevelopmentMerchant implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevelopmentMerchant.class);

    @ConfigurationProperties("processor.bootstrap")
    public record Properties(boolean enabled, String merchantKey) {
        @Override
        public String toString() {
            return "Properties[" + enabled + ", key <hidden>]";
        }
    }

    private final MerchantService merchants;
    private final Properties properties;

    public DevelopmentMerchant(MerchantService merchants, Properties properties) {
        this.merchants = merchants;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        merchants.put("coffee-corner", new MerchantService.PutMerchant("Coffee Corner", "5814", "Lisboa", "PT"));
        merchants.setKey("coffee-corner", "till", properties.merchantKey());
        log.info("Development merchant ready: coffee-corner (key 'till')");
    }
}
