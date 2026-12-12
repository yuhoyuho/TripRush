package com.triprush.spike.review.internal;

import com.triprush.spike.review.ReviewSummaryQuery;
import java.math.BigDecimal;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ReviewSummaryService implements ReviewSummaryQuery {
    private final JdbcClient jdbc;

    ReviewSummaryService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ReviewSummary> find(long stayId) {
        return jdbc.sql("select review_count, average_rating from stay_review_summaries where stay_id = ?")
                .param(stayId)
                .query((rs, n) -> new ReviewSummary(rs.getLong(1), rs.getObject(2, BigDecimal.class)))
                .optional();
    }
}
