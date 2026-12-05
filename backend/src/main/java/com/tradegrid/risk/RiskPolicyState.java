package com.tradegrid.risk;

public enum RiskPolicyState {
    DISARMED,
    ARMED,
    LOCKED,
    TRIGGERED_DISARMED,
    PAUSED_STALE_FEED,
    RECOVERY_PAUSED
}
