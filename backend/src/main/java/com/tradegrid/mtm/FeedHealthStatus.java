package com.tradegrid.mtm;

import java.util.List;

public record FeedHealthStatus(
        boolean healthy,
        String status,
        List<String> staleSymbols,
        List<String> indeterminateAskSymbols
) {
}
