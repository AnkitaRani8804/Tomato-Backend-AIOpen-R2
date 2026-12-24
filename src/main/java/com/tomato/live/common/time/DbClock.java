package com.tomato.live.common.time;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Provides authoritative database time from PostgreSQL NOW().
 * Domain logic (offer expiration, timeouts, scheduling) always uses PostgreSQL NOW() directly in SQL.
 */
@Component
public class DbClock {

    private static final Logger log = LoggerFactory.getLogger(DbClock.class);

    private final JdbcTemplate jdbcTemplate;

    public DbClock(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public OffsetDateTime now() {
        return jdbcTemplate.queryForObject("SELECT NOW()", OffsetDateTime.class);
    }

    /**
     * Formats PostgreSQL NOW() for API error envelopes without masking an underlying DB outage.
     */
    public String nowIsoSafe() {
        try {
            OffsetDateTime dbNow = now();
            if (dbNow != null) {
                return dbNow.withOffsetSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }
        } catch (Exception ex) {
            log.debug("Falling back to unknown timestamp during error serialization: {}", ex.getMessage());
        }
        return "UNKNOWN";
    }
}
