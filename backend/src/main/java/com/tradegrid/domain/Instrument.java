package com.tradegrid.domain;

import java.math.BigDecimal;
import java.time.LocalDate;

public record Instrument(
        long token,
        String tradingSymbol,
        Exchange exchange,
        String underlying,
        BigDecimal strike,
        LocalDate expiry,
        OptionType optionType,
        int lotSize,
        int freezeQty,
        BigDecimal tickSize,
        BigDecimal upperCircuit,
        BigDecimal lowerCircuit
) {
}
