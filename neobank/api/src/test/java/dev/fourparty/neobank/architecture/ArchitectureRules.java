package dev.fourparty.neobank.architecture;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.properties.CanBeAnnotated.Predicates.annotatedWith;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Repository;
import org.springframework.web.bind.annotation.RestController;

/**
 * The neobank's architecture rules (ADR 0006), as plain ArchUnit rules so they can be run against the
 * real code ({@link ArchitectureTest}) and against deliberately bad code ({@link ArchitectureRulesTest}).
 *
 * <p>Each rule uses {@code allowEmptyShould(true)}: early on there are no controllers or entities yet,
 * and ArchUnit would otherwise fail a rule that matches no classes at all.
 */
public final class ArchitectureRules {

    private ArchitectureRules() {}

    /** ADR 0002: a product never uses another product's code; it only knows the published contract. */
    public static final ArchRule NO_OTHER_PRODUCT_CODE = noClasses()
            .that()
            .resideInAPackage("dev.fourparty.neobank..")
            .should()
            .dependOnClassesThat(insideAnotherFourPartyProduct())
            .allowEmptyShould(true)
            .because("products integrate only through contracts/ (ADR 0002)");

    /**
     * ADR 0015: the fake external bank stands for a system outside the neobank. Nothing reaches it except
     * through the {@code rail} interfaces, so swapping it for a real client changes no other code, and
     * nothing can quietly read its tables through it.
     */
    public static final ArchRule FAKES_ONLY_THROUGH_RAIL_INTERFACES = noClasses()
            .that()
            .resideOutsideOfPackage("dev.fourparty.neobank.rail.fake..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("dev.fourparty.neobank.rail.fake..")
            .allowEmptyShould(true)
            .because("the fakes are an outside system, reached only through the rail interfaces (ADR 0015)");

    /** Controllers do HTTP only; persistence goes through a service (new-endpoint skill). */
    public static final ArchRule CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE = noClasses()
            .that()
            .areAnnotatedWith(RestController.class)
            .or()
            .areAnnotatedWith(Controller.class)
            .should()
            .dependOnClassesThat(persistenceTypes())
            .allowEmptyShould(true)
            .because("controllers parse, validate and map errors; services own transactions");

    /**
     * ADR 0004: a balance is never changed through Hibernate's dirty checking. Money columns end in
     * {@code _minor}, so their entity fields end in {@code Minor}; if an entity maps one, the mapping
     * must be read-only, which leaves explicit SQL as the only way to write it.
     */
    public static final ArchRule MONEY_FIELDS_ARE_READ_ONLY_IN_ENTITIES = fields().that()
            .areDeclaredInClassesThat()
            .areAnnotatedWith(Entity.class)
            .and()
            .haveNameEndingWith("Minor")
            .should(beReadOnlyColumns())
            .allowEmptyShould(true)
            .because("money moves only through explicit SQL, never JPA dirty checking (ADR 0004)");

    /**
     * ADR 0004, the other half: a read-only mapping stops dirty checking, but a JPQL bulk update
     * ({@code update Account a set a.balanceMinor = ...}) would still write a balance through JPA. Money
     * fields may appear in a {@code @Query}'s WHERE clause, never on the left of a SET assignment.
     */
    public static final ArchRule NO_JPQL_WRITES_TO_MONEY_FIELDS = methods()
            .that()
            .areAnnotatedWith(Query.class)
            .should(notAssignMoneyFields())
            .allowEmptyShould(true)
            .because("money moves only through explicit SQL in the ledger, never JPA (ADR 0004)");

    /** {@code set ... xxxMinor =}, case-insensitive, anywhere after SET (for example {@code a.balanceMinor =}). */
    private static final Pattern SET_MONEY_FIELD = Pattern.compile("(?is)\\bset\\b.*?\\w+Minor\\s*=");

    private static ArchCondition<JavaMethod> notAssignMoneyFields() {
        return new ArchCondition<>("not assign a *Minor field in a JPQL SET clause") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                String query = method.getAnnotationOfType(Query.class).value();
                // Only the part before WHERE can assign; a WHERE condition like "a.balanceMinor = 0" is fine.
                String beforeWhere = query.split("(?i)\\bwhere\\b", 2)[0];
                boolean assigns = SET_MONEY_FIELD.matcher(beforeWhere).find();
                String message = method.getFullName() + (assigns ? " writes a money field in JPQL" : " is fine");
                events.add(new SimpleConditionEvent(method, !assigns, message));
            }
        };
    }

    private static DescribedPredicate<JavaClass> insideAnotherFourPartyProduct() {
        return DescribedPredicate.describe("reside in another four-party product", javaClass -> {
            String pkg = javaClass.getPackageName();
            boolean fourParty = pkg.startsWith("dev.fourparty.");
            boolean neobank = pkg.equals("dev.fourparty.neobank") || pkg.startsWith("dev.fourparty.neobank.");
            return fourParty && !neobank;
        });
    }

    private static DescribedPredicate<JavaClass> persistenceTypes() {
        return assignableTo(org.springframework.data.repository.Repository.class)
                .or(annotatedWith(Repository.class))
                .or(assignableTo(JdbcTemplate.class))
                .or(assignableTo(NamedParameterJdbcTemplate.class))
                .or(assignableTo(JdbcClient.class))
                .or(assignableTo(EntityManager.class))
                .as("persistence types (repositories, JdbcTemplate, JdbcClient, EntityManager)");
    }

    private static ArchCondition<JavaField> beReadOnlyColumns() {
        return new ArchCondition<>("be mapped with @Column(insertable = false, updatable = false)") {
            @Override
            public void check(JavaField field, ConditionEvents events) {
                Optional<Column> column = field.tryGetAnnotationOfType(Column.class);
                boolean readOnly = column.isPresent()
                        && !column.get().insertable()
                        && !column.get().updatable();
                String message = field.getFullName()
                        + (readOnly
                                ? " is read-only"
                                : " is writable through JPA (missing @Column(insertable = false, updatable = false))");
                events.add(new SimpleConditionEvent(field, readOnly, message));
            }
        };
    }
}
