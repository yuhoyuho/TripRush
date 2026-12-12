package com.triprush;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;

/** ARCHITECTURE.md 구조 테스트: 네 모듈과 허용 의존 방향을 일반 CI에서 검증한다. */
@Tag("critical")
class ModularityTest {

    private final ApplicationModules modules = ApplicationModules.of(TripRushApplication.class);

    @Test
    void verifiesModuleBoundaries() {
        modules.verify();
    }

    @Test
    void declaresExactlyTheFourModules() {
        Set<String> names = modules.stream()
                .map(ApplicationModule::getIdentifier)
                .map(Object::toString)
                .collect(Collectors.toSet());
        assertThat(names).containsExactlyInAnyOrder("detail", "catalog", "review", "offer");
    }
}
