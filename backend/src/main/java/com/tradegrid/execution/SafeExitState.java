package com.tradegrid.execution;

public enum SafeExitState {
    IDLE,
    CANCELLING_OPEN_ORDERS,
    RECONCILING_POSITIONS,
    CLOSING_SHORTS,
    HALTED_STUCK_SHORT,
    CLOSING_LONGS,
    COMPLETED,
    CANCELLED
}
