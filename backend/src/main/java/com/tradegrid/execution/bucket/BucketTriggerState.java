package com.tradegrid.execution.bucket;

import java.math.BigDecimal;
import java.time.Instant;

public record BucketTriggerState(
        BucketPriceTrigger trigger,
        BigDecimal lastObservedPrice,
        boolean conditionMet,
        Instant conditionMetSince,
        long sustainedMs,
        boolean triggered,
        Instant triggeredAt,
        String statusNote
) {
}
