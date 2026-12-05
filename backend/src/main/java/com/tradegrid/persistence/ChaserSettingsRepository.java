package com.tradegrid.persistence;

import com.tradegrid.execution.ChaserConfig;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

@Repository
public class ChaserSettingsRepository {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public ChaserSettingsRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public ChaserConfig load() {
        List<String> rows = jdbcTemplate.query(
                "SELECT config_json FROM chaser_settings WHERE id = 1",
                (rs, rowNum) -> rs.getString("config_json")
        );
        if (rows.isEmpty()) {
            return ChaserConfig.defaults();
        }
        try {
            return objectMapper.readValue(rows.get(0), ChaserConfig.class);
        } catch (Exception e) {
            return ChaserConfig.defaults();
        }
    }

    public ChaserConfig save(ChaserConfig config) {
        String json = objectMapper.writeValueAsString(config);
        jdbcTemplate.update(
                """
                INSERT INTO chaser_settings (id, config_json, updated_at)
                VALUES (1, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    config_json = excluded.config_json,
                    updated_at = excluded.updated_at
                """,
                json,
                Instant.now().toString()
        );
        return config;
    }
}
