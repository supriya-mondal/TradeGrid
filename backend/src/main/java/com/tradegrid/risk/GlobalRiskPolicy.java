package com.tradegrid.risk;

import java.math.BigDecimal;
import java.time.Instant;

public record GlobalRiskPolicy(
        boolean profitTargetEnabled,
        BigDecimal profitTarget,
        boolean lossLimitEnabled,
        BigDecimal lossLimit,
        boolean lockAndTrailEnabled,
        BigDecimal lockActivationProfit,
        BigDecimal lockInitialFloor,
        BigDecimal trailStepGain,
        BigDecimal trailStepFloor,
        BigDecimal currentLockFloor,
        BigDecimal lockPeakProfit,
        long debounceMs,
        boolean includeExcludedInMtm,
        boolean armed,
        RiskPolicyState state,
        String lastTriggerReason,
        Instant lastTriggeredAt
) {
    public static GlobalRiskPolicy defaults() {
        return new GlobalRiskPolicy(
                false,
                new BigDecimal("30000.00"),
                false,
                new BigDecimal("-15000.00"),
                false,
                new BigDecimal("30000.00"),
                new BigDecimal("27500.00"),
                new BigDecimal("2000.00"),
                new BigDecimal("2000.00"),
                null,
                null,
                500L,
                true,
                false,
                RiskPolicyState.DISARMED,
                null,
                null
        );
    }

    public boolean anyTriggerEnabled() {
        return profitTargetEnabled || lossLimitEnabled || lockAndTrailEnabled;
    }

    public GlobalRiskPolicy withState(RiskPolicyState newState, boolean newArmed) {
        return new GlobalRiskPolicy(
                profitTargetEnabled,
                profitTarget,
                lossLimitEnabled,
                lossLimit,
                lockAndTrailEnabled,
                lockActivationProfit,
                lockInitialFloor,
                trailStepGain,
                trailStepFloor,
                currentLockFloor,
                lockPeakProfit,
                debounceMs,
                includeExcludedInMtm,
                newArmed,
                newState,
                lastTriggerReason,
                lastTriggeredAt
        );
    }
}
