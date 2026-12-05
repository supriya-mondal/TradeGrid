package com.tradegrid.persistence;

import com.tradegrid.domain.AuditEvent;
import com.tradegrid.domain.AuditSeverity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

@Repository
public class AuditEventRepository {

    private final JdbcTemplate jdbcTemplate;

    public AuditEventRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public AuditEvent insert(AuditSeverity severity, String category, String message, String metadataJson, Instant timestamp) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO audit_events (timestamp, severity, category, message, metadata_json) VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, timestamp.toString());
            ps.setString(2, severity.name());
            ps.setString(3, category);
            ps.setString(4, message);
            ps.setString(5, metadataJson);
            return ps;
        }, keyHolder);

        Number key = keyHolder.getKey();
        long id = key != null ? key.longValue() : 0L;
        return new AuditEvent(id, timestamp, severity, category, message, metadataJson);
    }

    public List<AuditEvent> findRecent(int limit) {
        return jdbcTemplate.query(
                "SELECT id, timestamp, severity, category, message, metadata_json FROM audit_events ORDER BY id DESC LIMIT ?",
                (rs, rowNum) -> new AuditEvent(
                        rs.getLong("id"),
                        Instant.parse(rs.getString("timestamp")),
                        AuditSeverity.valueOf(rs.getString("severity")),
                        rs.getString("category"),
                        rs.getString("message"),
                        rs.getString("metadata_json")
                ),
                limit
        );
    }

    public synchronized int deleteAll() {
        return jdbcTemplate.update("DELETE FROM audit_events");
    }

    public synchronized int deleteOlderThan(Instant cutoff) {
        return jdbcTemplate.update(
                "DELETE FROM audit_events WHERE timestamp < ?",
                cutoff.toString()
        );
    }
}
