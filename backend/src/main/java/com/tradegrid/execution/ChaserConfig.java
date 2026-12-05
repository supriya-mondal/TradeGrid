package com.tradegrid.execution;

import java.math.BigDecimal;

public record ChaserConfig(
        int shortBufferTicks,
        long shortRepriceMs,
        long shortEscalationMs,
        BigDecimal shortSafetyCapPct,
        BigDecimal shortSafetyCapMinRupees,
        LongStartMode longStartMode,
        long longStepIntervalMs,
        int longStepTicks,
        int maxModsBeforeReplace,
        BigDecimal tickSize,
        ExitSequenceMode defaultSequenceMode,
        int defaultBatchLots
) {
    public static ChaserConfig defaults() {
        return new ChaserConfig(
                2,
                500L,
                3000L,
                new BigDecimal("0.02"),
                new BigDecimal("2.00"),
                LongStartMode.BEST_BID,
                1500L,
                1,
                20,
                new BigDecimal("0.05"),
                ExitSequenceMode.ALL_SHORTS_THEN_ALL_LONGS,
                5
        );
    }
}
