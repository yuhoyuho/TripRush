package com.triprush.spike.catalog.internal;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "stays")
class StayEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;
    @Column(nullable = false, length = 200)
    String name;
    @Column(nullable = false, columnDefinition = "TEXT")
    String description;
    @Column(name = "sale_status", nullable = false, length = 16)
    String saleStatus;
    @Column(name = "time_zone", nullable = false, length = 64)
    String timeZone;
    @Column(name = "created_at", nullable = false)
    Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    Instant updatedAt;

    protected StayEntity() {
    }

    StayEntity(String name, String description, String saleStatus, String timeZone, Instant now) {
        this.name = name;
        this.description = description;
        this.saleStatus = saleStatus;
        this.timeZone = timeZone;
        this.createdAt = now;
        this.updatedAt = now;
    }
}
