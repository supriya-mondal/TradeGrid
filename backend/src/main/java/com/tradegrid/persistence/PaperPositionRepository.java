package com.tradegrid.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Repository
public class PaperPositionRepository {

    public record PaperPositionRow(
            String tradingSymbol,
            String exchange,
            String product,
            long instrumentToken,
            int netQty,
            BigDecimal averagePrice,
            BigDecimal realizedPnl,
            int buyQty,
            int sellQty,
            BigDecimal buyAvg,
            BigDecimal sellAvg,
            Instant updatedAt
    ) {
        public PaperPositionRow(
                String tradingSymbol,
                String exchange,
                String product,
                long instrumentToken,
                int netQty,
                BigDecimal averagePrice,
                BigDecimal realizedPnl,
                Instant updatedAt
        ) {
            this(
                    tradingSymbol,
                    exchange,
                    product,
                    instrumentToken,
                    netQty,
                    averagePrice,
                    realizedPnl,
                    netQty > 0 ? netQty : 0,
                    netQty < 0 ? Math.abs(netQty) : 0,
                    netQty > 0 ? averagePrice : BigDecimal.ZERO,
                    netQty < 0 ? averagePrice : BigDecimal.ZERO,
                    updatedAt
            );
        }
    }

    private final JdbcTemplate jdbcTemplate;

    public PaperPositionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<PaperPositionRow> findAll() {
        return jdbcTemplate.query(
                "SELECT trading_symbol, exchange, product, instrument_token, net_qty, average_price, realized_pnl, buy_qty, sell_qty, buy_avg, sell_avg, updated_at FROM paper_positions ORDER BY trading_symbol",
                (rs, rowNum) -> new PaperPositionRow(
                        rs.getString("trading_symbol"),
                        rs.getString("exchange"),
                        rs.getString("product"),
                        rs.getLong("instrument_token"),
                        rs.getInt("net_qty"),
                        new BigDecimal(rs.getString("average_price")),
                        new BigDecimal(rs.getString("realized_pnl")),
                        rs.getInt("buy_qty"),
                        rs.getInt("sell_qty"),
                        new BigDecimal(rs.getString("buy_avg")),
                        new BigDecimal(rs.getString("sell_avg")),
                        Instant.parse(rs.getString("updated_at"))
                )
        );
    }

    public void upsert(PaperPositionRow row) {
        jdbcTemplate.update(
                """
                INSERT INTO paper_positions (trading_symbol, exchange, product, instrument_token, net_qty, average_price, realized_pnl, buy_qty, sell_qty, buy_avg, sell_avg, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(trading_symbol) DO UPDATE SET
                    exchange = excluded.exchange,
                    product = excluded.product,
                    instrument_token = excluded.instrument_token,
                    net_qty = excluded.net_qty,
                    average_price = excluded.average_price,
                    realized_pnl = excluded.realized_pnl,
                    buy_qty = excluded.buy_qty,
                    sell_qty = excluded.sell_qty,
                    buy_avg = excluded.buy_avg,
                    sell_avg = excluded.sell_avg,
                    updated_at = excluded.updated_at
                """,
                row.tradingSymbol(),
                row.exchange(),
                row.product(),
                row.instrumentToken(),
                row.netQty(),
                row.averagePrice().toPlainString(),
                row.realizedPnl().toPlainString(),
                row.buyQty(),
                row.sellQty(),
                (row.buyAvg() != null ? row.buyAvg() : BigDecimal.ZERO).toPlainString(),
                (row.sellAvg() != null ? row.sellAvg() : BigDecimal.ZERO).toPlainString(),
                row.updatedAt().toString()
        );
    }

    public void deleteBySymbol(String tradingSymbol) {
        jdbcTemplate.update("DELETE FROM paper_positions WHERE trading_symbol = ?", tradingSymbol);
    }

    public void deleteAll() {
        jdbcTemplate.update("DELETE FROM paper_positions");
    }
}
