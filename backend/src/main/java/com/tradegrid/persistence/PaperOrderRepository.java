package com.tradegrid.persistence;

import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Repository
public class PaperOrderRepository {

    private final JdbcTemplate jdbcTemplate;

    public PaperOrderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public java.util.Optional<BrokerOrder> findById(String orderId) {
        List<BrokerOrder> rows = jdbcTemplate.query(
                "SELECT order_id, trading_symbol, exchange, product, side, order_type, price, quantity, filled_qty, status, status_message, placed_at FROM paper_orders WHERE order_id = ?",
                (rs, rowNum) -> new BrokerOrder(
                        rs.getString("order_id"),
                        rs.getString("trading_symbol"),
                        Exchange.valueOf(rs.getString("exchange")),
                        ProductType.valueOf(rs.getString("product")),
                        OrderSide.valueOf(rs.getString("side")),
                        OrderType.valueOf(rs.getString("order_type")),
                        new BigDecimal(rs.getString("price")),
                        rs.getInt("quantity"),
                        rs.getInt("filled_qty"),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("status_message"),
                        Instant.parse(rs.getString("placed_at"))
                ),
                orderId
        );
        return rows.stream().findFirst();
    }

    public List<BrokerOrder> findOpenOrders() {
        return jdbcTemplate.query(
                "SELECT order_id, trading_symbol, exchange, product, side, order_type, price, quantity, filled_qty, status, status_message, placed_at FROM paper_orders WHERE status = 'OPEN' ORDER BY placed_at DESC",
                (rs, rowNum) -> new BrokerOrder(
                        rs.getString("order_id"),
                        rs.getString("trading_symbol"),
                        Exchange.valueOf(rs.getString("exchange")),
                        ProductType.valueOf(rs.getString("product")),
                        OrderSide.valueOf(rs.getString("side")),
                        OrderType.valueOf(rs.getString("order_type")),
                        new BigDecimal(rs.getString("price")),
                        rs.getInt("quantity"),
                        rs.getInt("filled_qty"),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("status_message"),
                        Instant.parse(rs.getString("placed_at"))
                )
        );
    }

    public void insert(BrokerOrder order) {
        jdbcTemplate.update(
                """
                INSERT INTO paper_orders (order_id, trading_symbol, exchange, product, side, order_type, price, quantity, filled_qty, status, status_message, placed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                order.orderId(),
                order.tradingSymbol(),
                order.exchange().name(),
                order.product().name(),
                order.side().name(),
                order.orderType().name(),
                order.price().toPlainString(),
                order.quantity(),
                order.filledQty(),
                order.status().name(),
                order.statusMessage(),
                order.placedAt().toString()
        );
    }

    public void updateOrder(String orderId, BigDecimal price, int quantity, int filledQty, OrderStatus status, String statusMessage) {
        jdbcTemplate.update(
                """
                UPDATE paper_orders
                SET price = ?, quantity = ?, filled_qty = ?, status = ?, status_message = ?
                WHERE order_id = ?
                """,
                price.toPlainString(),
                quantity,
                filledQty,
                status.name(),
                statusMessage,
                orderId
        );
    }

    public void deleteAll() {
        jdbcTemplate.update("DELETE FROM paper_orders");
    }
}
