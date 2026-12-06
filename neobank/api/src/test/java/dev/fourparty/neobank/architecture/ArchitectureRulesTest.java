package dev.fourparty.neobank.architecture;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import dev.fourparty.neobank.architecture.fixtures.ProductBoundaryFixtures;
import org.junit.jupiter.api.Test;
import testfixtures.architecture.LayeringAndMoneyFixtures;

/**
 * Proves each architecture rule catches what it should. With almost no production code yet, a rule
 * that silently matched nothing would pass forever; these tests run every rule against small
 * deliberately bad (and good) classes in the fixture classes.
 */
class ArchitectureRulesTest {

    @Test
    void catchesCodeThatUsesAnotherProduct() {
        JavaClasses classes = new ClassFileImporter().importClasses(ProductBoundaryFixtures.UsesAnotherProduct.class);

        assertThatThrownBy(() -> ArchitectureRules.NO_OTHER_PRODUCT_CODE.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ForeignProductClient");
    }

    @Test
    void allowsCodeThatUsesOnlyTheNeobank() {
        JavaClasses classes = new ClassFileImporter().importClasses(ProductBoundaryFixtures.UsesOnlyTheNeobank.class);

        assertThatCode(() -> ArchitectureRules.NO_OTHER_PRODUCT_CODE.check(classes))
                .doesNotThrowAnyException();
    }

    @Test
    void catchesCodeThatReachesIntoTheFakeBank() {
        JavaClasses classes =
                new ClassFileImporter().importClasses(ProductBoundaryFixtures.UsesTheFakeBankDirectly.class);

        assertThatThrownBy(() -> ArchitectureRules.FAKES_ONLY_THROUGH_RAIL_INTERFACES.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("FakeExternalBank");
    }

    @Test
    void allowsCodeThatUsesTheRailInterface() {
        JavaClasses classes = new ClassFileImporter().importClasses(ProductBoundaryFixtures.UsesTheRailInterface.class);

        assertThatCode(() -> ArchitectureRules.FAKES_ONLY_THROUGH_RAIL_INTERFACES.check(classes))
                .doesNotThrowAnyException();
    }

    @Test
    void catchesAControllerThatQueriesTheDatabase() {
        JavaClasses classes = new ClassFileImporter().importClasses(LayeringAndMoneyFixtures.ControllerUsingJdbc.class);

        assertThatThrownBy(() -> ArchitectureRules.CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("JdbcTemplate");
    }

    @Test
    void catchesAControllerThatUsesASpringDataRepository() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(
                        LayeringAndMoneyFixtures.ControllerUsingARepository.class,
                        LayeringAndMoneyFixtures.ThingRepository.class);

        assertThatThrownBy(() -> ArchitectureRules.CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ThingRepository");
    }

    @Test
    void allowsAControllerThatCallsAService() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(
                        LayeringAndMoneyFixtures.ControllerUsingAService.class,
                        LayeringAndMoneyFixtures.ThingService.class);

        assertThatCode(() -> ArchitectureRules.CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE.check(classes))
                .doesNotThrowAnyException();
    }

    @Test
    void catchesAnEntityWhoseBalanceHibernateCouldWrite() {
        JavaClasses classes =
                new ClassFileImporter().importClasses(LayeringAndMoneyFixtures.WritableBalanceEntity.class);

        assertThatThrownBy(() -> ArchitectureRules.MONEY_FIELDS_ARE_READ_ONLY_IN_ENTITIES.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("balanceMinor");
    }

    @Test
    void catchesAnEntityWhoseBalanceIsOnlyHalfProtected() {
        JavaClasses classes =
                new ClassFileImporter().importClasses(LayeringAndMoneyFixtures.UpdatableBalanceEntity.class);

        assertThatThrownBy(() -> ArchitectureRules.MONEY_FIELDS_ARE_READ_ONLY_IN_ENTITIES.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("balanceMinor");
    }

    @Test
    void allowsAnEntityWithAReadOnlyBalance() {
        JavaClasses classes =
                new ClassFileImporter().importClasses(LayeringAndMoneyFixtures.ReadOnlyBalanceEntity.class);

        assertThatCode(() -> ArchitectureRules.MONEY_FIELDS_ARE_READ_ONLY_IN_ENTITIES.check(classes))
                .doesNotThrowAnyException();
    }

    @Test
    void catchesAJpqlUpdateThatWritesABalance() {
        JavaClasses classes =
                new ClassFileImporter().importClasses(LayeringAndMoneyFixtures.RepositoryWritingABalance.class);

        assertThatThrownBy(() -> ArchitectureRules.NO_JPQL_WRITES_TO_MONEY_FIELDS.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("credit");
    }

    @Test
    void allowsAJpqlUpdateThatOnlyReadsABalanceInItsWhereClause() {
        JavaClasses classes =
                new ClassFileImporter().importClasses(LayeringAndMoneyFixtures.RepositoryReadingABalance.class);

        assertThatCode(() -> ArchitectureRules.NO_JPQL_WRITES_TO_MONEY_FIELDS.check(classes))
                .doesNotThrowAnyException();
    }
}
