package com.tradegrid.mtm;

import java.math.BigDecimal;

public record DepthSweepResult(
        BigDecimal sweepPrice,
        BigDecimal realPnl,
        boolean thinBook,
        boolean illiquid,
        boolean indeterminateAsk
) {
}
