package com.triprush.review.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.triprush.TripRushApplication;
import com.triprush.review.ReviewSummary;
import com.triprush.review.ReviewSummaryQuery;
import com.triprush.support.MySqlContainerSupport;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** DATA_MODEL 리뷰 요약 불변식과 review 공개 조회. 요약 없는 숙소는 빈 결과다. */
@Tag("integration")
@SpringBootTest(classes = TripRushApplication.class)
class ReviewSummaryIntegrationTest {

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    ReviewSummaryQuery reviews;

    long stay;

    @BeforeEach
    void clean() {
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
        jdbc.sql("insert into stays (name, description, sale_status, time_zone, created_at, updated_at) "
                + "values ('n', 'd', 'ACTIVE', 'Asia/Seoul', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))").update();
        stay = jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    void insertSummary(long stayId, long count, String rating) {
        jdbc.sql("insert into stay_review_summaries values (?, ?, ?, UTC_TIMESTAMP(6))")
                .params(stayId, count, rating == null ? null : new BigDecimal(rating)).update();
    }

    @Test
    void returnsSummaryOrEmpty() {
        assertThat(reviews.find(stay)).isEmpty();
        insertSummary(stay, 12, "4.50");
        assertThat(reviews.find(stay)).contains(new ReviewSummary(12, new BigDecimal("4.50")));
    }

    @Test
    void zeroReviewsHaveNoRating() {
        insertSummary(stay, 0, null);
        assertThat(reviews.find(stay)).contains(new ReviewSummary(0, null));
    }

    @Test
    void ratingBoundariesAndReferencesAreEnforced() {
        for (Object[] bad : new Object[][] {{0L, "4.00"}, {3L, null}, {3L, "0.99"}, {3L, "5.01"}, {-1L, null}}) {
            long count = (Long) bad[0];
            String rating = (String) bad[1];
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> insertSummary(stay, count, rating))
                    .as("count=%s rating=%s", count, rating).isInstanceOf(UncategorizedSQLException.class);
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> insertSummary(stay + 1000, 1, "4.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
        insertSummary(stay, 1, "1.00");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> insertSummary(stay, 2, "5.00"))
                .isInstanceOf(DataIntegrityViolationException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.sql("delete from stays where id = ?").param(stay).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
