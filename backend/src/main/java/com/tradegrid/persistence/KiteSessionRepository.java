package com.tradegrid.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class KiteSessionRepository {

    public record KiteSessionRow(
            String userId,
            String encryptedAccessToken,
            String encryptedPublicToken,
            Instant expiresAt,
            Instant updatedAt
    ) {
    }

    private final JdbcTemplate jdbcTemplate;

    public KiteSessionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void save(
            String userId,
            String encryptedAccessToken,
            String encryptedPublicToken,
            Instant expiresAt
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO kite_sessions (id, user_id, encrypted_access_token, encrypted_public_token, expires_at, updated_at)
                VALUES (1, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    user_id = excluded.user_id,
                    encrypted_access_token = excluded.encrypted_access_token,
                    encrypted_public_token = excluded.encrypted_public_token,
                    expires_at = excluded.expires_at,
                    updated_at = excluded.updated_at
                """,
                userId,
                encryptedAccessToken,
                encryptedPublicToken,
                expiresAt.toString(),
                Instant.now().toString()
        );
    }

    public Optional<KiteSessionRow> findActive() {
        List<KiteSessionRow> rows = jdbcTemplate.query(
                "SELECT user_id, encrypted_access_token, encrypted_public_token, expires_at, updated_at FROM kite_sessions WHERE id = 1",
                (rs, rowNum) -> new KiteSessionRow(
                        rs.getString("user_id"),
                        rs.getString("encrypted_access_token"),
                        rs.getString("encrypted_public_token"),
                        Instant.parse(rs.getString("expires_at")),
                        Instant.parse(rs.getString("updated_at"))
                )
        );
        return rows.stream().findFirst();
    }

    public void deleteAll() {
        jdbcTemplate.update("DELETE FROM kite_sessions");
    }
}
