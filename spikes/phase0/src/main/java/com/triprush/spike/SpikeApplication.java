package com.triprush.spike;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Phase 0 spike root: module boundaries, persistence, HTTP and resilience checks only. */
@SpringBootApplication
public class SpikeApplication {
    public static void main(String[] args) {
        SpringApplication.run(SpikeApplication.class, args);
    }
}
