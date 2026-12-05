package com.tradegrid.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public class PositionExclusionRepository {

    public record PositionExclusionRow(
            String tradingSymbol,
            boolean excluded,
            boolean allowNakedOverride
    ) {
    }

    private final JdbcTemplate jdbcTemplate;

    public PositionExclusionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<PositionExclusionRow> findAll() {
        return jdbcTemplate.query(
                "SELECT trading_symbol, excluded, allow_naked_override FROM position_exclusions",
                (rs, rowNum) -> new PositionExclusionRow(
                        rs.getString("trading_symbol"),
                        rs.getInt("excluded") != 0,
                        rs.getInt("allow_naked_override") != 0
                )
        );
    }

    public synchronized void upsert(PositionExclusionRow row) {
        jdbcTemplate.update(
                """
                INSERT INTO position_exclusions (trading_symbol, excluded, allow_naked_override, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(trading_symbol) DO UPDATE SET
                    excluded = excluded.excluded,
                    allow_naked_override = excluded.allow_naked_override,
                    updated_at = excluded.updated_at
                """,
                row.tradingSymbol(),
                row.excluded() ? 1 : 0,
                row.allowNakedOverride() ? 1 : 0,
                Instant.now().toString()
        );
    }

    public synchronized void deleteAll() {
        jdbcTemplate.update("DELETE FROM position_exclusions");
    }
}
