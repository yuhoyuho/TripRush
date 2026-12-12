package com.triprush.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/** 테스트 JVM당 MySQL 컨테이너 1개(TEST_STRATEGY 격리 규칙). 이미지는 빌드가 고정한다(mysql:8.4.13). */
public final class MySqlContainerSupport {
    public static final MySQLContainer MYSQL = new MySQLContainer(
            DockerImageName.parse(System.getProperty("triprush.mysql.image", "mysql:8.4.13")));

    static {
        MYSQL.start();
    }

    private MySqlContainerSupport() {
    }

    /** DATA_MODEL 연결 규칙: 세션 시간대를 UTC로 고정한다. */
    public static String jdbcUrl() {
        return MYSQL.getJdbcUrl() + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MySqlContainerSupport::jdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }
}
