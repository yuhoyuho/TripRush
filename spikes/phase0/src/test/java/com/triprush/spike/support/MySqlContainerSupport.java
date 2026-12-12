package com.triprush.spike.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/** One MySQL container for the whole test JVM; image pinned by the build (mysql:8.4.13). */
public final class MySqlContainerSupport {
    public static final MySQLContainer MYSQL = new MySQLContainer(
            DockerImageName.parse(System.getProperty("triprush.mysql.image", "mysql:8.4.13")));

    static {
        MYSQL.start();
    }

    private MySqlContainerSupport() {
    }

    public static String jdbcUrl() {
        return MYSQL.getJdbcUrl() + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MySqlContainerSupport::jdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }
}
