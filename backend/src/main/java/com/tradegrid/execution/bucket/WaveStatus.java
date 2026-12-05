package com.tradegrid.execution.bucket;

public enum WaveStatus {
    PENDING,
    BUY_SUBMITTED,
    BUY_FILLED,
    SELL_SUBMITTED,
    COMPLETED,
    HALTED_NEEDS_ATTENTION,
    CANCELLED
}
