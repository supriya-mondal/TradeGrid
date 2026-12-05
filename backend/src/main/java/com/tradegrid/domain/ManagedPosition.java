package com.tradegrid.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

public record ManagedPosition(
        String tradingSymbol,
        Exchange exchange,
        ProductType product,
        long instrumentToken,
        String underlying,
        BigDecimal strike,
        LocalDate expiry,
        OptionType optionType,
        int lotSize,
        int netQty,
        int lots,
        PositionType positionType,
        BigDecimal averagePrice,
        BigDecimal liveRealPrice,
        BigDecimal realPnl,
        BigDecimal realizedPnl,
        int buyQty,
        int sellQty,
        BigDecimal buyAvg,
        BigDecimal sellAvg,
        boolean thinBook,
        boolean illiquid,
        boolean stale,
        boolean indeterminateAsk,
        Instant lastTickAt
) {
    public ManagedPosition(
            String tradingSymbol,
            Exchange exchange,
            ProductType product,
            long instrumentToken,
            String underlying,
            BigDecimal strike,
            LocalDate expiry,
            OptionType optionType,
            int lotSize,
            int netQty,
            int lots,
            PositionType positionType,
            BigDecimal averagePrice,
            BigDecimal liveRealPrice,
            BigDecimal realPnl,
            BigDecimal realizedPnl,
            boolean thinBook,
            boolean illiquid,
            boolean stale,
            boolean indeterminateAsk,
            Instant lastTickAt
    ) {
        this(
                tradingSymbol,
                exchange,
                product,
                instrumentToken,
                underlying,
                strike,
                expiry,
                optionType,
                lotSize,
                netQty,
                lots,
                positionType,
                averagePrice,
                liveRealPrice,
                realPnl,
                realizedPnl,
                0,
                0,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                thinBook,
                illiquid,
                stale,
                indeterminateAsk,
                lastTickAt
        );
    }
}
