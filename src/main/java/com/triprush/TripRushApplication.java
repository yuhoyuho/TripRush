package com.triprush;

import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/** TripRush 숙소 상세·가격 재확인 모듈러 모놀리스 진입점. 모듈 경계는 docs/ARCHITECTURE.md를 따른다. */
@SpringBootApplication
public class TripRushApplication {
    public static void main(String[] args) {
        SpringApplication.run(TripRushApplication.class, args);
    }

    /** Wall clock for calendar checks and checkedAt; elapsed time uses System.nanoTime (PROJECT_PLAN 6.1). */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
