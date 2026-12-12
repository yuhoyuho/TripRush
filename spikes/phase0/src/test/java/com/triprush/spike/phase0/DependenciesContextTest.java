package com.triprush.spike.phase0;

import static org.assertj.core.api.Assertions.assertThat;

import com.triprush.spike.SpikeApplication;
import com.triprush.spike.support.MySqlContainerSupport;
import java.io.DataInputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.SpringVersion;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** §14.2 dependencies: pinned Java/Boot/Framework resolve, compile to Java 21 bytecode and start a minimal context. */
@SpringBootTest
class DependenciesContextTest {
    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
    }

    @Autowired
    ApplicationContext context;

    @Test
    void runtimeMatchesPinnedCandidates() {
        assertThat(Runtime.version().feature()).isEqualTo(21);
        assertThat(SpringBootVersion.getVersion()).isEqualTo("4.1.3");
        assertThat(SpringVersion.getVersion()).startsWith("7.0.");
        assertThat(org.hibernate.Version.getVersionString()).startsWith("7.");
        System.out.printf("java=%s boot=%s framework=%s hibernate=%s%n", Runtime.version(),
                SpringBootVersion.getVersion(), SpringVersion.getVersion(), org.hibernate.Version.getVersionString());
    }

    @Test
    void classesAreJava21Bytecode() throws Exception {
        try (InputStream in = SpikeApplication.class.getResourceAsStream("SpikeApplication.class");
             DataInputStream data = new DataInputStream(in)) {
            assertThat(data.readInt()).isEqualTo(0xCAFEBABE);
            data.readUnsignedShort();
            assertThat(data.readUnsignedShort()).isEqualTo(65);
        }
    }

    @Test
    void minimalContextStartsWithFlywayAndJpa() {
        assertThat(context.getBean(org.flywaydb.core.Flyway.class).info().current().getVersion().getVersion())
                .isEqualTo("1");
        assertThat(context.getBeanNamesForType(jakarta.persistence.EntityManagerFactory.class)).hasSize(1);
    }
}
