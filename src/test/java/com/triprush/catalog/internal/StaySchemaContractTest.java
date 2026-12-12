package com.triprush.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.triprush.TripRushApplication;
import com.triprush.support.MySqlContainerSupport;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.TimeZone;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** PROJECT_PLAN 14.4 Phase 1 DB 계약 픽스처: 판매 상태 정확 일치, NULL 거부, UTC 왕복(DATA_MODEL 불변식). */
@Tag("integration")
@Tag("critical")
@SpringBootTest(classes = TripRushApplication.class)
class StaySchemaContractTest {

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
    }

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clean() {
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
    }

    private long insertStay(String status, Instant at) {
        jdbc.sql("insert into stays (name, description, sale_status, time_zone, created_at, updated_at) "
                        + "values ('n', 'd', ?, 'Asia/Seoul', ?, ?)")
                .params(status, Timestamp.from(at), Timestamp.from(at)).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    private long insertStay(String status) {
        return insertStay(status, Instant.parse("2026-12-20T00:00:00Z"));
    }

    @Test
    void flywayAppliedTheBaselineMigration() {
        assertThat(jdbc.sql("select count(*) from flyway_schema_history where version = '1' and success = 1")
                .query(Integer.class).single()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "INACTIVE"})
    void acceptsExactSaleStatus(String status) {
        assertThat(insertStay(status)).isPositive();
    }

    /** MySQL CHECK 위반은 오류 3819이며 Spring 7이 분류하지 않는다(ADR-0003). */
    @ParameterizedTest
    @ValueSource(strings = {"active", "ACTIVE ", "Inactive", "UNKNOWN", ""})
    void rejectsNonExactSaleStatus(String status) {
        assertThatThrownBy(() -> insertStay(status))
                .isInstanceOf(UncategorizedSQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(3819));
    }

    @Test
    void rejectsNullSaleStatus() {
        assertThatThrownBy(() -> insertStay(null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void storesInstantsAsUtcMicrosecondsUnderNonUtcJvm() {
        assertThat(TimeZone.getDefault().getID()).isEqualTo("Asia/Seoul");
        Instant at = Instant.parse("2026-12-20T00:00:00.123456Z");
        long id = insertStay("ACTIVE", at);

        String stored = jdbc.sql("select date_format(created_at, '%Y-%m-%d %H:%i:%s.%f') from stays where id = ?")
                .param(id).query(String.class).single();
        Timestamp readBack = jdbc.sql("select created_at from stays where id = ?")
                .param(id).query(Timestamp.class).single();

        assertThat(stored).isEqualTo("2026-12-20 00:00:00.123456");
        assertThat(readBack.toInstant()).isEqualTo(at);
    }
}
