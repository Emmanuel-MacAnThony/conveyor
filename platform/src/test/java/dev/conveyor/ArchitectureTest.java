package dev.conveyor;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Java has no Go-style {@code internal/}, so these rules are what keep the layers honest.
 * The packages are empty at first; allowEmptyShould stops the rules failing until
 * code arrives, and from then on they guard it.
 */
@AnalyzeClasses(packages = "dev.conveyor", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    // Core logic stays plain Java, so its tests run in milliseconds without starting Spring.
    @ArchTest
    static final ArchRule coreLogicDoesNotUseSpring = noClasses()
            .that().resideInAnyPackage("..domain..", "..usecases..", "dev.conveyor.pkg..")
            .should().dependOnClassesThat().resideInAPackage("org.springframework..")
            .allowEmptyShould(true);

    // Rules and use cases declare what they need (ports); infra plugs in from the outside.
    // If a use case imported infra directly, swapping the store would mean rewriting logic.
    @ArchTest
    static final ArchRule coreLogicDoesNotReachOutward = noClasses()
            .that().resideInAnyPackage("..domain..", "..usecases..")
            .should().dependOnClassesThat().resideInAnyPackage("..infra..", "..internal.api..", "..apps..")
            .allowEmptyShould(true);

    // Handlers translate and delegate. They never touch storage themselves.
    @ArchTest
    static final ArchRule handlersDoNotTouchInfra = noClasses()
            .that().resideInAPackage("..internal.api..")
            .should().dependOnClassesThat().resideInAPackage("..infra..")
            .allowEmptyShould(true);
}
