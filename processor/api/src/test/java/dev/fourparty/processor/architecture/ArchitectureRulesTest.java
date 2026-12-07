package dev.fourparty.processor.architecture;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.RestController;

/**
 * Proves the architecture rules catch what they should, on deliberately bad classes. NO_JPA has no case
 * here: JPA isn't on the classpath, so such a class wouldn't compile; the rule guards against someone
 * adding the dependency.
 */
class ArchitectureRulesTest {

    @RestController
    static class ControllerWithJdbc {
        @SuppressWarnings("unused")
        private JdbcTemplate jdbc;
    }

    @Test
    void aControllerUsingJdbcIsCaught() {
        JavaClasses classes = new ClassFileImporter().importClasses(ControllerWithJdbc.class);
        assertThatThrownBy(() -> ArchitectureRules.CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE.check(classes))
                .isInstanceOf(AssertionError.class);
    }
}
