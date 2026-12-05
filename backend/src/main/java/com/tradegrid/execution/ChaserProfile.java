package com.tradegrid.execution;

public enum ChaserProfile {
    SHORT_EXIT,
    LONG_EXIT,
    ENTRY_BUY,
    ENTRY_SELL;

    public boolean isBuySide() {
        return this == SHORT_EXIT || this == ENTRY_BUY;
    }

    public boolean isSellSide() {
        return this == LONG_EXIT || this == ENTRY_SELL;
    }
}
