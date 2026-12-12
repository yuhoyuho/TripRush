package com.triprush;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** ARCHITECTURE.md 구조 테스트: offer 헥사고날 규칙(ArchUnit)과 공개 API의 Entity·Repository·internal 비노출. */
@Tag("critical")
class ArchitectureRulesTest {
    static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.triprush");

    @Test
    void offerDomainIsPureJava() {
        noClasses().that().resideInAPackage("com.triprush.offer.internal.domain..")
                .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta..",
                        "com.triprush.offer.internal.application..", "com.triprush.offer.internal.adapter..")
                .check(CLASSES);
    }

    @Test
    void offerApplicationDoesNotReferenceAdapters() {
        noClasses().that().resideInAPackage("com.triprush.offer.internal.application..")
                .should().dependOnClassesThat().resideInAPackage("com.triprush.offer.internal.adapter..")
                .check(CLASSES);
    }

    @Test
    void publicModuleApisExposeNoAdapterPersistenceOrInternalTypes() {
        noClasses().that().resideInAnyPackage("com.triprush.offer", "com.triprush.catalog", "com.triprush.review")
                .should().dependOnClassesThat().resideInAnyPackage("..internal..", "jakarta.persistence..",
                        "org.springframework.data..", "tools.jackson..", "org.apache.hc..")
                .check(CLASSES);
    }
}
