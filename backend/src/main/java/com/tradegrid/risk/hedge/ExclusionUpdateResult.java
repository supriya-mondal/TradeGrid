package com.tradegrid.risk.hedge;

import java.util.List;

public record ExclusionUpdateResult(
        String tradingSymbol,
        boolean excluded,
        boolean allowNakedOverride,
        List<String> unexcludedMatchingLongHedges,
        String warningMessage
) {
}
