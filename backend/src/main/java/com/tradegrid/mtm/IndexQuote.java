package com.tradegrid.mtm;

import java.math.BigDecimal;
import java.time.Instant;

public record IndexQuote(
        String symbol,
        String label,
        BigDecimal lastPrice,
        BigDecimal change,
        BigDecimal changePct,
        Instant updatedAt
) {
}
