package com.triprush.catalog;

import java.time.ZoneId;

/** Current sale state and local time zone read directly from the database for the price re-check. */
public record SaleState(long id, boolean active, ZoneId timeZone) {
}
