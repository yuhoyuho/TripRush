package com.triprush.catalog;

import java.time.ZoneId;

/** Basic stay information for the detail API (cacheable). Only ACTIVE stays are returned. */
public record StaySummary(long id, String name, String description, ZoneId timeZone) {
}
