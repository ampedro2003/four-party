package dev.fourparty.processor.architecture;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.properties.CanBeAnnotated.Predicates.annotatedWith;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Repository;
import org.springframework.web.bind.annotation.RestController;

/**
 * The processor's architecture rules (ADR 0006), as plain ArchUnit rules so they can be run against the
 * real code ({@link ArchitectureTest}) and against deliberately bad code ({@link ArchitectureRulesTest}).
 */
public final class ArchitectureRules {

    private ArchitectureRules() {}

    /** ADR 0002: a product never uses another product's code; it only knows the published contract. */
    public static final ArchRule NO_OTHER_PRODUCT_CODE = noClasses()
            .that()
            .resideInAPackage("dev.fourparty.processor..")
            .should()
            .dependOnClassesThat(insideAnotherFourPartyProduct())
            .allowEmptyShould(true)
            .because("products integrate only through contracts/ (ADR 0002)");

    /** Controllers do HTTP only; persistence goes through a service (new-endpoint skill). */
    public static final ArchRule CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE = noClasses()
            .that()
            .areAnnotatedWith(RestController.class)
            .or()
            .areAnnotatedWith(Controller.class)
            .should()
            .dependOnClassesThat(assignableTo(JdbcTemplate.class).or(annotatedWith(Repository.class)))
            .allowEmptyShould(true)
            .because("controllers parse, validate and map errors; services own transactions");

    /** PR1 design: the processor uses JdbcTemplate only; no JPA anywhere. */
    public static final ArchRule NO_JPA = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("jakarta.persistence..", "org.hibernate..", "org.springframework.data.jpa..")
            .allowEmptyShould(true)
            .because("every processor table is written with explicit SQL (PR1 design)");

    private static DescribedPredicate<JavaClass> insideAnotherFourPartyProduct() {
        return DescribedPredicate.describe("reside in another four-party product", javaClass -> {
            String pkg = javaClass.getPackageName();
            boolean fourParty = pkg.startsWith("dev.fourparty.");
            boolean processor = pkg.equals("dev.fourparty.processor") || pkg.startsWith("dev.fourparty.processor.");
            return fourParty && !processor;
        });
    }
}
