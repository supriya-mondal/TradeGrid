package com.tradegrid.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record OrderBookSnapshot(
        long instrumentToken,
        String tradingSymbol,
        List<DepthLevel> bids,
        List<DepthLevel> asks,
        BigDecimal ltp,
        Instant lastTickAt
) {
}
