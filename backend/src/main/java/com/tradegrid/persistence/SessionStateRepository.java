package com.tradegrid.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class SessionStateRepository {

    private final JdbcTemplate jdbcTemplate;

    public SessionStateRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<String> get(String key) {
        List<String> results = jdbcTemplate.query(
                "SELECT value FROM session_state WHERE key = ?",
                (rs, rowNum) -> rs.getString("value"),
                key
        );
        return results.stream().findFirst();
    }

    public void put(String key, String value) {
        jdbcTemplate.update(
                """
                INSERT INTO session_state (key, value, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at
                """,
                key, value, Instant.now().toString()
        );
    }
}
