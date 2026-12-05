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
        BigDecimal buyAvg,
        BigDecimal sellAvg,
        Instrument instrument
) {
    public BrokerPosition(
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
        this(
                tradingSymbol,
                exchange,
                product,
                instrumentToken,
                netQty,
                averagePrice,
                realizedPnl,
                buyQty,
                sellQty,
                buyQty > 0 ? averagePrice : BigDecimal.ZERO,
                sellQty > 0 ? averagePrice : BigDecimal.ZERO,
                instrument
        );
    }
}
