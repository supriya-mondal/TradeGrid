package com.tradegrid.persistence;

import com.tradegrid.risk.GlobalRiskPolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class RiskPolicyRepository {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public RiskPolicyRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public Optional<GlobalRiskPolicy> load() {
        List<String> rows = jdbcTemplate.query(
                "SELECT policy_json FROM risk_policy WHERE id = 1",
                (rs, rowNum) -> rs.getString("policy_json")
        );
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(objectMapper.readValue(rows.get(0), GlobalRiskPolicy.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public synchronized GlobalRiskPolicy save(GlobalRiskPolicy policy) {
        String json = objectMapper.writeValueAsString(policy);
        jdbcTemplate.update(
                """
                INSERT INTO risk_policy (id, policy_json, updated_at)
                VALUES (1, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    policy_json = excluded.policy_json,
                    updated_at = excluded.updated_at
                """,
                json,
                Instant.now().toString()
        );
        return policy;
    }
}
