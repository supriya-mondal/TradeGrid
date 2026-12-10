package com.tradegrid.persistence;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@Component
public class SqliteSchemaInitializer {

    private final JdbcTemplate jdbcTemplate;
    private final String datasourceUrl;

    public SqliteSchemaInitializer(
            JdbcTemplate jdbcTemplate,
            @Value("${spring.datasource.url:jdbc:sqlite:./data/tradegrid.db}") String datasourceUrl
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.datasourceUrl = datasourceUrl;
    }

    @PostConstruct
    public void initialize() {
        ensureDataDirectory();
        jdbcTemplate.execute("PRAGMA journal_mode=WAL");
        jdbcTemplate.execute("PRAGMA busy_timeout=5000");

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS audit_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    timestamp TEXT NOT NULL,
                    severity TEXT NOT NULL,
                    category TEXT NOT NULL,
                    message TEXT NOT NULL,
                    metadata_json TEXT
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS session_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS paper_positions (
                    trading_symbol TEXT PRIMARY KEY,
                    exchange TEXT NOT NULL,
                    product TEXT NOT NULL,
                    instrument_token INTEGER NOT NULL,
                    net_qty INTEGER NOT NULL,
                    average_price TEXT NOT NULL,
                    realized_pnl TEXT NOT NULL,
                    buy_qty INTEGER NOT NULL DEFAULT 0,
                    sell_qty INTEGER NOT NULL DEFAULT 0,
                    buy_avg TEXT NOT NULL DEFAULT '0',
                    sell_avg TEXT NOT NULL DEFAULT '0',
                    updated_at TEXT NOT NULL
                )
                """);
        addColumnIfMissing("paper_positions", "buy_qty INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing("paper_positions", "sell_qty INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing("paper_positions", "buy_avg TEXT NOT NULL DEFAULT '0'");
        addColumnIfMissing("paper_positions", "sell_avg TEXT NOT NULL DEFAULT '0'");

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS paper_orders (
                    order_id TEXT PRIMARY KEY,
                    trading_symbol TEXT NOT NULL,
                    exchange TEXT NOT NULL,
                    product TEXT NOT NULL,
                    side TEXT NOT NULL,
                    order_type TEXT NOT NULL,
                    price TEXT NOT NULL,
                    quantity INTEGER NOT NULL,
                    filled_qty INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    status_message TEXT,
                    placed_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS kite_sessions (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    user_id TEXT NOT NULL,
                    encrypted_access_token TEXT NOT NULL,
                    encrypted_public_token TEXT,
                    expires_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS safe_exit_runs (
                    run_id TEXT PRIMARY KEY,
                    exit_mode TEXT NOT NULL,
                    sequence_mode TEXT NOT NULL,
                    batch_lots INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    decision_real_mtm TEXT,
                    stuck_shorts TEXT,
                    summary TEXT,
                    started_at TEXT NOT NULL,
                    completed_at TEXT
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS execution_orders (
                    order_id TEXT PRIMARY KEY,
                    run_id TEXT,
                    chaser_id TEXT NOT NULL,
                    trading_symbol TEXT NOT NULL,
                    side TEXT NOT NULL,
                    quantity INTEGER NOT NULL,
                    filled_qty INTEGER NOT NULL,
                    limit_price TEXT NOT NULL,
                    mod_count INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS chaser_settings (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    config_json TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS risk_policy (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    policy_json TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS position_exclusions (
                    trading_symbol TEXT PRIMARY KEY,
                    excluded INTEGER NOT NULL,
                    allow_naked_override INTEGER NOT NULL DEFAULT 0,
                    updated_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS entry_buckets (
                    bucket_id TEXT PRIMARY KEY,
                    sequential INTEGER NOT NULL,
                    barrier_mode TEXT NOT NULL,
                    status TEXT NOT NULL,
                    summary TEXT,
                    trigger_json TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);
        addColumnIfMissing("entry_buckets", "trigger_json TEXT");

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS entry_bucket_legs (
                    leg_id TEXT PRIMARY KEY,
                    bucket_id TEXT NOT NULL,
                    trading_symbol TEXT NOT NULL,
                    exchange TEXT NOT NULL,
                    product TEXT NOT NULL,
                    side TEXT NOT NULL,
                    option_type TEXT NOT NULL,
                    total_lots INTEGER NOT NULL,
                    lot_size INTEGER NOT NULL,
                    limit_price TEXT NOT NULL,
                    use_chaser INTEGER NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS execution_waves (
                    wave_id TEXT PRIMARY KEY,
                    bucket_id TEXT NOT NULL,
                    wave_index INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    legs_json TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS bucket_hedge_links (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bucket_id TEXT NOT NULL,
                    short_symbol TEXT NOT NULL,
                    long_symbol TEXT NOT NULL,
                    created_at TEXT NOT NULL
                )
                """);
    }

    private void addColumnIfMissing(String table, String columnDef) {
        try {
            jdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN " + columnDef);
        } catch (Exception ignored) {
            // SQLite throws duplicate column name when column already exists
        }
    }

    private void ensureDataDirectory() {
        if (datasourceUrl == null || !datasourceUrl.startsWith("jdbc:sqlite:")) {
            return;
        }
        String filePart = datasourceUrl.substring("jdbc:sqlite:".length());
        int queryIdx = filePart.indexOf('?');
        if (queryIdx >= 0) {
            filePart = filePart.substring(0, queryIdx);
        }
        if (filePart.isBlank() || ":memory:".equals(filePart)) {
            return;
        }
        Path dbPath = Path.of(filePart);
        Path parent = dbPath.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create SQLite directory: " + parent, e);
            }
        }
    }
}
