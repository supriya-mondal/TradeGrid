package com.tradegrid.domain;

import java.math.BigDecimal;

public record OrderRequest(
        String tradingSymbol,
        Exchange exchange,
        ProductType product,
        OrderSide side,
        OrderType orderType,
        BigDecimal price,
        int quantity,
        String tag
) {
}
