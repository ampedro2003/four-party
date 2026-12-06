package dev.fourparty.neobank.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** Runs the architecture rules against the neobank's production code (tests are not imported). */
@AnalyzeClasses(packages = "dev.fourparty.neobank", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule noOtherProductCode = ArchitectureRules.NO_OTHER_PRODUCT_CODE;

    @ArchTest
    static final ArchRule controllersDoNotTouchPersistence = ArchitectureRules.CONTROLLERS_DO_NOT_TOUCH_PERSISTENCE;

    @ArchTest
    static final ArchRule moneyFieldsAreReadOnlyInEntities = ArchitectureRules.MONEY_FIELDS_ARE_READ_ONLY_IN_ENTITIES;

    @ArchTest
    static final ArchRule fakesOnlyThroughRailInterfaces = ArchitectureRules.FAKES_ONLY_THROUGH_RAIL_INTERFACES;

    @ArchTest
    static final ArchRule noJpqlWritesToMoneyFields = ArchitectureRules.NO_JPQL_WRITES_TO_MONEY_FIELDS;
}
