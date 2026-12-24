package com.tomato.live.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Idempotently seeds 4 documented test accounts (CUSTOMER, RESTAURANT, RIDER, ADMIN) on startup
 * when SEED_PASSWORD is supplied via environment variable. Never hardcodes credentials in code.
 */
@Component
public class SeedUsersRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(SeedUsersRunner.class);

    private static final List<SeedUser> SEED_USERS = List.of(
            new SeedUser("customer@tomato.local", "Demo Customer", Role.CUSTOMER),
            new SeedUser("restaurant@tomato.local", "Demo Restaurant", Role.RESTAURANT),
            new SeedUser("rider@tomato.local", "Demo Rider", Role.RIDER),
            new SeedUser("admin@tomato.local", "Demo Admin", Role.ADMIN)
    );

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final String seedPassword;

    public SeedUsersRunner(
            JdbcTemplate jdbc,
            PasswordEncoder passwordEncoder,
            @Value("${SEED_PASSWORD:}") String seedPassword
    ) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.seedPassword = seedPassword;
    }

    @Override
    public void run(String... args) {
        if (seedPassword == null || seedPassword.isBlank()) {
            log.info("Skipping demo user seeding: SEED_PASSWORD env var is not set");
            return;
        }
        String hash = passwordEncoder.encode(seedPassword);
        int created = 0;
        for (SeedUser seed : SEED_USERS) {
            UUID id = UUID.randomUUID();
            int inserted = jdbc.update("""
                    INSERT INTO users (id, email, full_name, role, password_hash, created_at)
                    VALUES (?, ?, ?, ?, ?, NOW())
                    ON CONFLICT (email) DO NOTHING
                    """,
                    id, seed.email(), seed.fullName(), seed.role().name(), hash
            );
            if (inserted == 1) {
                created++;
                if (seed.role() == Role.RIDER) {
                    jdbc.update("""
                            INSERT INTO riders (id, user_id, display_name, status, capacity, active_load, created_at, updated_at)
                            VALUES (?, ?, ?, 'ONLINE', 2, 0, NOW(), NOW())
                            ON CONFLICT (user_id) DO NOTHING
                            """,
                            id, id, seed.fullName()
                    );
                }
            }
        }
        if (created > 0) {
            log.info("Seeded {} demo user accounts", created);
        }
    }

    private record SeedUser(String email, String fullName, Role role) {}
}
