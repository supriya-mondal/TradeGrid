package com.tradegrid.risk;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record RiskStatusSnapshot(
        GlobalRiskPolicy policy,
        RiskPolicyState effectiveState,
        BigDecimal evaluatedMtm,
        BigDecimal eligibleRealMtm,
        BigDecimal excludedRealMtm,
        RiskTriggerType activeBreachType,
        long activeBreachElapsedMs,
        Map<String, Boolean> excludedSymbols,
        Map<String, Boolean> allowNakedOverrides,
        Map<String, List<String>> hedgeWarnings,
        Set<String> protectedHedgeSymbols
) {
}
