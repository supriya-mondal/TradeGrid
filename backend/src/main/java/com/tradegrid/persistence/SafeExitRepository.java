package com.tradegrid.persistence;

import com.tradegrid.execution.SafeExitRunSnapshot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class SafeExitRepository {

    public record ExecutionOrderRow(
            String orderId,
            String runId,
            String chaserId,
            String tradingSymbol,
            String side,
            int quantity,
            int filledQty,
            BigDecimal limitPrice,
            int modCount,
            String status
    ) {
    }

    private final JdbcTemplate jdbcTemplate;

    public SafeExitRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public synchronized void upsertRun(SafeExitRunSnapshot run) {
        String stuck = run.stuckShorts() == null ? "" : String.join(",", run.stuckShorts());
        jdbcTemplate.update(
                """
                INSERT INTO safe_exit_runs (
                    run_id, exit_mode, sequence_mode, batch_lots, state, decision_real_mtm, stuck_shorts, summary, started_at, completed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(run_id) DO UPDATE SET
                    state = excluded.state,
                    stuck_shorts = excluded.stuck_shorts,
                    summary = excluded.summary,
                    completed_at = excluded.completed_at
                """,
                run.runId(),
                run.exitMode().name(),
                run.sequenceMode().name(),
                run.batchLots(),
                run.state().name(),
                run.decisionRealMtm() != null ? run.decisionRealMtm().toPlainString() : "0.00",
                stuck,
                run.summary(),
                run.startedAt().toString(),
                run.completedAt() != null ? run.completedAt().toString() : null
        );
    }

    public synchronized void upsertExecutionOrder(ExecutionOrderRow row) {
        String now = Instant.now().toString();
        jdbcTemplate.update(
                """
                INSERT INTO execution_orders (
                    order_id, run_id, chaser_id, trading_symbol, side, quantity, filled_qty, limit_price, mod_count, status, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(order_id) DO UPDATE SET
                    filled_qty = excluded.filled_qty,
                    limit_price = excluded.limit_price,
                    mod_count = excluded.mod_count,
                    status = excluded.status,
                    updated_at = excluded.updated_at
                """,
                row.orderId(),
                row.runId(),
                row.chaserId(),
                row.tradingSymbol(),
                row.side(),
                row.quantity(),
                row.filledQty(),
                row.limitPrice().toPlainString(),
                row.modCount(),
                row.status(),
                now,
                now
        );
    }

    public List<ExecutionOrderRow> findOrdersByRunId(String runId) {
        return jdbcTemplate.query(
                "SELECT order_id, run_id, chaser_id, trading_symbol, side, quantity, filled_qty, limit_price, mod_count, status FROM execution_orders WHERE run_id = ? ORDER BY rowid ASC",
                (rs, rowNum) -> new ExecutionOrderRow(
                        rs.getString("order_id"),
                        rs.getString("run_id"),
                        rs.getString("chaser_id"),
                        rs.getString("trading_symbol"),
                        rs.getString("side"),
                        rs.getInt("quantity"),
                        rs.getInt("filled_qty"),
                        new BigDecimal(rs.getString("limit_price")),
                        rs.getInt("mod_count"),
                        rs.getString("status")
                ),
                runId
        );
    }

    public Optional<String> findRunStateById(String runId) {
        List<String> states = jdbcTemplate.query(
                "SELECT state FROM safe_exit_runs WHERE run_id = ?",
                (rs, rowNum) -> rs.getString("state"),
                runId
        );
        return states.isEmpty() ? Optional.empty() : Optional.ofNullable(states.get(0));
    }
}
