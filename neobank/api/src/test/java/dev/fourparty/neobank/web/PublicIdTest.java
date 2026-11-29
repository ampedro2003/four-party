package dev.fourparty.neobank.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PublicIdTest {

    @Test
    void encodesTheSmallestAndLargestUuid() {
        assertThat(PublicId.encode("usr", new UUID(0, 0))).isEqualTo("usr_00000000000000000000000000");
        assertThat(PublicId.encode("usr", new UUID(-1L, -1L))).isEqualTo("usr_7ZZZZZZZZZZZZZZZZZZZZZZZZZ");
    }

    @Test
    void roundTrips() {
        for (int i = 0; i < 1000; i++) {
            UUID id = UUID.randomUUID();
            assertThat(PublicId.decode("acc", PublicId.encode("acc", id))).hasValue(id);
        }
    }

    @Test
    void keepsTheOrderOfTheUuidSoV7IdsSortByCreationTime() {
        List<UUID> sorted = new ArrayList<>();
        for (long high = 0; high < 50; high++) {
            sorted.add(new UUID(high << 16, 0)); // increasing top bits, like a UUIDv7 timestamp
        }
        List<String> encoded =
                sorted.stream().map(id -> PublicId.encode("txn", id)).toList();

        assertThat(encoded).isSorted();
    }

    @Test
    void matchesTheSharedIdPattern() {
        assertThat(PublicId.encode("usr", UUID.randomUUID())).matches("^[a-z]{2,8}_[0-9A-HJKMNP-TV-Z]{26}$");
    }

    @Test
    void refusesAnythingThatIsNotAValidIdWithThisPrefix() {
        String valid = PublicId.encode("usr", UUID.randomUUID());

        assertThat(PublicId.decode("acc", valid)).isEmpty(); // wrong prefix
        assertThat(PublicId.decode("usr", valid.substring(0, valid.length() - 1)))
                .isEmpty(); // too short
        assertThat(PublicId.decode("usr", "usr_8ZZZZZZZZZZZZZZZZZZZZZZZZZ")).isEmpty(); // > 128 bits
        assertThat(PublicId.decode("usr", "usr_0000000000000000000000000U")).isEmpty(); // not Crockford
        assertThat(PublicId.decode("usr", "usr_0000000000000000000000000a")).isEmpty(); // lowercase
        assertThat(PublicId.decode("usr", null)).isEmpty();
    }
}
