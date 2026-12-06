package dev.fourparty.neobank.architecture.fixtures;

import dev.fourparty.elsewhere.ForeignProductClient;
import java.time.Clock;

/**
 * Classes for the product-boundary rule in {@code ArchitectureRulesTest}. They must live inside
 * {@code dev.fourparty.neobank}, because that rule only looks at neobank classes. They carry no
 * Spring annotations, so component scanning ignores them when a test starts the application.
 */
@SuppressWarnings("unused")
public final class ProductBoundaryFixtures {

    private ProductBoundaryFixtures() {}

    /** Breaks ADR 0002: uses a class from another product. */
    public static class UsesAnotherProduct {
        private final ForeignProductClient client = new ForeignProductClient();
    }

    /** Fine: uses only the JDK and the neobank itself. */
    public static class UsesOnlyTheNeobank {
        private final Clock clock = Clock.systemUTC();
    }

    /** Breaks ADR 0015: talks to the fake bank's class instead of the ExternalBank interface. */
    public static class UsesTheFakeBankDirectly {
        dev.fourparty.neobank.rail.fake.FakeExternalBank bank;
    }

    /** Fine: knows only the interface. */
    public static class UsesTheRailInterface {
        dev.fourparty.neobank.rail.ExternalBank bank;
    }
}
