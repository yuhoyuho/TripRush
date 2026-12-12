package com.triprush.spike.phase0;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.triprush.fixture.cycle.CycleRoot;
import com.triprush.fixture.forbidden.ForbiddenRoot;
import com.triprush.fixture.internal.InternalRoot;
import com.triprush.fixture.omitted.OmittedRoot;
import com.triprush.spike.SpikeApplication;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.Violations;

/** §14.2 module-boundary: PROJECT_PLAN 3.3 rules on the real Modulith/ArchUnit versions and Java 21 classes. */
class ModuleBoundaryTest {
    /** Fixtures live in test sources, which Modulith excludes by default. */
    private static ApplicationModules fixture(Class<?> root) {
        return ApplicationModules.of(root, location -> true);
    }

    @Test
    void spikeStructureVerifies() {
        ApplicationModules modules = ApplicationModules.of(SpikeApplication.class);
        assertThat(modules.stream().map(m -> m.getIdentifier().toString()))
                .containsExactlyInAnyOrder("catalog", "detail", "offer", "review");
        assertThatCode(modules::verify).doesNotThrowAnyException();
    }

    @Test
    void emptyAllowListRejectsOfferToCatalog() {
        assertThatThrownBy(() -> fixture(ForbiddenRoot.class).verify())
                .isInstanceOf(Violations.class)
                .hasMessageContaining("offer")
                .hasMessageContaining("catalog");
    }

    @Test
    void cyclesAreRejected() {
        assertThatThrownBy(() -> fixture(CycleRoot.class).verify())
                .isInstanceOf(Violations.class)
                .hasMessageContaining("Cycle");
    }

    @Test
    void internalTypesAreNotPublicApi() {
        assertThatThrownBy(() -> fixture(InternalRoot.class).verify())
                .isInstanceOf(Violations.class)
                .hasMessageContaining("non-exposed");
    }

    @Test
    void omittedAllowListDoesNotRestrict() {
        // Same dependency as the forbidden fixture, but allowedDependencies is omitted: no restriction applies.
        assertThatCode(() -> fixture(OmittedRoot.class).verify()).doesNotThrowAnyException();
    }

    @Test
    void offerHexagonalRules() {
        JavaClasses offer = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.triprush.spike.offer");
        noClasses().that().resideInAPackage("..offer.internal.domain..")
                .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta..",
                        "..offer.internal.application..", "..offer.internal.adapter..")
                .check(offer);
        noClasses().that().resideInAPackage("..offer.internal.application..")
                .should().dependOnClassesThat().resideInAPackage("..offer.internal.adapter..")
                .check(offer);
        noClasses().that().resideInAPackage("com.triprush.spike.offer")
                .should().dependOnClassesThat().resideInAPackage("..offer.internal.adapter..")
                .check(offer);
    }

    @Test
    void hexagonalRuleDetectsDtoLeak() {
        JavaClasses leak = new ClassFileImporter().importPackages("com.triprush.fixture.leak");
        assertThatThrownBy(() -> noClasses().that().resideInAPackage("com.triprush.fixture.leak.offer")
                .should().dependOnClassesThat().resideInAPackage("..adapter..")
                .check(leak)).isInstanceOf(AssertionError.class);
    }
}
