package com.tradegrid.domain;

import java.math.BigDecimal;

public record DepthLevel(
        BigDecimal price,
        int quantity,
        int orders
) {
}
