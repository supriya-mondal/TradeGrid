package com.tradegrid.domain;

import java.math.BigDecimal;

public record BrokerPosition(
        String tradingSymbol,
        String exchange,
        String product,
        long instrumentToken,
        int netQty,
        BigDecimal averagePrice,
        BigDecimal realizedPnl,
        int buyQty,
        int sellQty,
        Instrument instrument
) {
}
