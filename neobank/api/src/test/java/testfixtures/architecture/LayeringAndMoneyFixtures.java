package testfixtures.architecture;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.RestController;

/**
 * Deliberately bad (and good) controllers and entities for {@code ArchitectureRulesTest}.
 *
 * <p>They live outside {@code dev.fourparty.neobank} on purpose: Spring scans that package for
 * components and entities when a test starts the application, and these classes must never become
 * beans or Hibernate mappings. The layering and money rules don't filter by package, so they still
 * apply to these classes.
 */
@SuppressWarnings("unused")
public final class LayeringAndMoneyFixtures {

    private LayeringAndMoneyFixtures() {}

    /** Breaks the layering: a controller running SQL itself. */
    @RestController
    public static class ControllerUsingJdbc {
        private final JdbcTemplate jdbc;

        public ControllerUsingJdbc(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }
    }

    /** Breaks the layering: a controller calling a Spring Data repository. */
    @RestController
    public static class ControllerUsingARepository {
        private final ThingRepository things;

        public ControllerUsingARepository(ThingRepository things) {
            this.things = things;
        }
    }

    /** Fine: a controller that delegates to a service. */
    @RestController
    public static class ControllerUsingAService {
        private final ThingService service;

        public ControllerUsingAService(ThingService service) {
            this.service = service;
        }
    }

    public interface ThingRepository extends CrudRepository<ReadOnlyBalanceEntity, UUID> {}

    /** Breaks ADR 0004: a JPQL bulk update writing a balance, bypassing the read-only mapping. */
    public interface RepositoryWritingABalance {
        @Query("update ReadOnlyBalanceEntity e set e.balanceMinor = e.balanceMinor + :x where e.id = :id")
        int credit(UUID id, long x);
    }

    /** Fine: a guarded update that only reads the balance in its WHERE clause. */
    public interface RepositoryReadingABalance {
        @Query("update ReadOnlyBalanceEntity e set e.id = e.id where e.id = :id and e.balanceMinor = 0")
        int touchIfEmpty(UUID id);
    }

    public static class ThingService {}

    /** Breaks ADR 0004: Hibernate's dirty checking could write this balance. */
    @Entity
    public static class WritableBalanceEntity {
        @Id
        private UUID id;

        private long balanceMinor;
    }

    /** Breaks ADR 0004: still updatable, so a changed field would be flushed. */
    @Entity
    public static class UpdatableBalanceEntity {
        @Id
        private UUID id;

        @Column(insertable = false)
        private long balanceMinor;
    }

    /** Fine: Hibernate can read the balance but never write it. */
    @Entity
    public static class ReadOnlyBalanceEntity {
        @Id
        private UUID id;

        @Column(insertable = false, updatable = false)
        private long balanceMinor;
    }
}
