package com.tradegrid.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Repository
public class EntryBucketRepository {

    public record HedgeLinkRow(
            String bucketId,
            String shortSymbol,
            String longSymbol,
            Instant createdAt
    ) {
    }

    private final JdbcTemplate jdbcTemplate;

    public EntryBucketRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public synchronized void upsertBucket(
            String bucketId,
            boolean sequential,
            String barrierMode,
            String status,
            String summary,
            Instant createdAt,
            Instant updatedAt
    ) {
        upsertBucket(bucketId, sequential, barrierMode, status, summary, createdAt, updatedAt, null);
    }

    public synchronized void upsertBucket(
            String bucketId,
            boolean sequential,
            String barrierMode,
            String status,
            String summary,
            Instant createdAt,
            Instant updatedAt,
            String triggerJson
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO entry_buckets (bucket_id, sequential, barrier_mode, status, summary, trigger_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(bucket_id) DO UPDATE SET
                    status = excluded.status,
                    summary = excluded.summary,
                    trigger_json = COALESCE(excluded.trigger_json, entry_buckets.trigger_json),
                    updated_at = excluded.updated_at
                """,
                bucketId,
                sequential ? 1 : 0,
                barrierMode,
                status,
                summary,
                triggerJson,
                createdAt.toString(),
                updatedAt.toString()
        );
    }

    public synchronized void updateBucketDefinition(
            String bucketId,
            boolean sequential,
            String barrierMode,
            String status,
            String summary,
            Instant updatedAt,
            String triggerJson
    ) {
        jdbcTemplate.update(
                """
                UPDATE entry_buckets
                SET sequential = ?,
                    barrier_mode = ?,
                    status = ?,
                    summary = ?,
                    trigger_json = ?,
                    updated_at = ?
                WHERE bucket_id = ?
                """,
                sequential ? 1 : 0,
                barrierMode,
                status,
                summary,
                triggerJson,
                updatedAt.toString(),
                bucketId
        );
    }

    public synchronized void deleteLegsAndWaves(String bucketId) {
        jdbcTemplate.update("DELETE FROM entry_bucket_legs WHERE bucket_id = ?", bucketId);
        jdbcTemplate.update("DELETE FROM execution_waves WHERE bucket_id = ?", bucketId);
    }

    public synchronized void saveLeg(
            String legId,
            String bucketId,
            String tradingSymbol,
            String exchange,
            String product,
            String side,
            String optionType,
            int totalLots,
            int lotSize,
            BigDecimal limitPrice,
            boolean useChaser
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO entry_bucket_legs (
                    leg_id, bucket_id, trading_symbol, exchange, product, side, option_type, total_lots, lot_size, limit_price, use_chaser
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(leg_id) DO UPDATE SET
                    total_lots = excluded.total_lots,
                    limit_price = excluded.limit_price,
                    use_chaser = excluded.use_chaser
                """,
                legId,
                bucketId,
                tradingSymbol,
                exchange,
                product,
                side,
                optionType,
                totalLots,
                lotSize,
                limitPrice.toPlainString(),
                useChaser ? 1 : 0
        );
    }

    public synchronized void upsertWave(
            String waveId,
            String bucketId,
            int waveIndex,
            String status,
            String legsJson,
            Instant updatedAt
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO execution_waves (wave_id, bucket_id, wave_index, status, legs_json, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(wave_id) DO UPDATE SET
                    status = excluded.status,
                    legs_json = excluded.legs_json,
                    updated_at = excluded.updated_at
                """,
                waveId,
                bucketId,
                waveIndex,
                status,
                legsJson,
                updatedAt.toString()
        );
    }

    public synchronized void saveHedgeLink(String bucketId, String shortSymbol, String longSymbol) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bucket_hedge_links WHERE bucket_id = ? AND short_symbol = ? AND long_symbol = ?",
                Integer.class,
                bucketId,
                shortSymbol,
                longSymbol
        );
        if (count != null && count > 0) {
            return;
        }
        jdbcTemplate.update(
                "INSERT INTO bucket_hedge_links (bucket_id, short_symbol, long_symbol, created_at) VALUES (?, ?, ?, ?)",
                bucketId,
                shortSymbol,
                longSymbol,
                Instant.now().toString()
        );
    }

    public Set<String> findLinkedLongSymbols(String shortSymbol) {
        List<String> rows = jdbcTemplate.query(
                "SELECT DISTINCT long_symbol FROM bucket_hedge_links WHERE short_symbol = ?",
                (rs, rowNum) -> rs.getString("long_symbol"),
                shortSymbol
        );
        return new LinkedHashSet<>(rows);
    }

    public Map<String, Set<String>> findAllHedgeLinks() {
        List<HedgeLinkRow> rows = jdbcTemplate.query(
                "SELECT bucket_id, short_symbol, long_symbol, created_at FROM bucket_hedge_links",
                (rs, rowNum) -> new HedgeLinkRow(
                        rs.getString("bucket_id"),
                        rs.getString("short_symbol"),
                        rs.getString("long_symbol"),
                        Instant.parse(rs.getString("created_at"))
                )
        );
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (HedgeLinkRow row : rows) {
            result.computeIfAbsent(row.shortSymbol(), k -> new LinkedHashSet<>()).add(row.longSymbol());
        }
        return result;
    }

    public synchronized int markRunningBucketsRecoveryPaused() {
        return jdbcTemplate.update(
                "UPDATE entry_buckets SET status = 'RECOVERY_PAUSED', updated_at = ? WHERE status IN ('RUNNING', 'WAITING_TRIGGER')",
                Instant.now().toString()
        );
    }
}
