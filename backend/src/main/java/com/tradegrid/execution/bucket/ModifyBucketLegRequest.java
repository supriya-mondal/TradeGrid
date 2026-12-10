package com.tradegrid.execution.bucket;

import java.math.BigDecimal;

public record ModifyBucketLegRequest(
        BigDecimal limitPrice,
        Integer lots,
        Boolean useChaser
) {
}
