-- PROJECT_PLAN 4.1. sale_status CHECK uses a binary comparison so collation cannot accept 'active' or 'ACTIVE '.
CREATE TABLE stays (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    description TEXT NOT NULL,
    sale_status VARCHAR(16) NOT NULL,
    time_zone VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    CONSTRAINT ck_stays_sale_status CHECK (CAST(sale_status AS BINARY) IN (CAST('ACTIVE' AS BINARY), CAST('INACTIVE' AS BINARY)))
);

CREATE TABLE stay_review_summaries (
    stay_id BIGINT PRIMARY KEY,
    review_count BIGINT NOT NULL,
    average_rating DECIMAL(3,2) NULL,
    updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_review_summary_stay FOREIGN KEY (stay_id) REFERENCES stays (id) ON DELETE RESTRICT,
    CONSTRAINT ck_review_count CHECK (review_count >= 0),
    CONSTRAINT ck_review_rating CHECK (
        (review_count = 0 AND average_rating IS NULL)
        OR (review_count > 0 AND average_rating IS NOT NULL AND average_rating BETWEEN 1.00 AND 5.00))
);
