package com.tradegrid.execution;

import java.math.BigDecimal;
import java.time.Instant;

public record ChaserTaskSnapshot(
        String chaserId,
        String runId,
        String tradingSymbol,
        ChaserProfile profile,
        int targetQty,
        int filledQty,
        BigDecimal currentLimitPrice,
        int modificationCount,
        int maxModsBeforeReplace,
        ChaserStatus status,
        String currentOrderId,
        String message,
        Instant updatedAt
) {
}
