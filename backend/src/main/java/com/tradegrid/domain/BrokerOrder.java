package com.tradegrid.domain;

import java.math.BigDecimal;
import java.time.Instant;

public record BrokerOrder(
        String orderId,
        String tradingSymbol,
        Exchange exchange,
        ProductType product,
        OrderSide side,
        OrderType orderType,
        BigDecimal price,
        int quantity,
        int filledQty,
        OrderStatus status,
        String statusMessage,
        Instant placedAt
) {
}
