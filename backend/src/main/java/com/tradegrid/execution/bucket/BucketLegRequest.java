package com.tradegrid.execution.bucket;

import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.ProductType;

import java.math.BigDecimal;

public record BucketLegRequest(
        String tradingSymbol,
        ProductType product,
        OrderSide side,
        int lots,
        BigDecimal desiredLimitPrice,
        boolean useChaser
) {
}
