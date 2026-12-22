package com.triprush.support;

import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/**
 * Runs an insert and returns its generated key from the same statement. A separate {@code select last_insert_id()}
 * is per connection, so with a pool it depends on getting the same connection back.
 */
public final class GeneratedId {
    private GeneratedId() {
    }

    public static long insert(JdbcClient.StatementSpec insert) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        insert.update(key);
        return Objects.requireNonNull(key.getKey(), "generated key").longValue();
    }
}
