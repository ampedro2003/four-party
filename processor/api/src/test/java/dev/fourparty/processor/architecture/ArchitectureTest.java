package dev.fourparty.processor.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** Runs the architecture rules against the processor's production code (tests are not imported). */
@AnalyzeClasses(packages = "dev.fourparty.processor", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule noOtherProductCode = ArchitectureRules.NO_OTHER_PRODUCT_CODE;

    @ArchTest
    static final ArchRule controllersDoNotTouchPersistence = ArchitectureRules.CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE;

    @ArchTest
    static final ArchRule noJpa = ArchitectureRules.NO_JPA;
}
