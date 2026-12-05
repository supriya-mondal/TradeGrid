package com.tradegrid.execution;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record SafeExitRunSnapshot(
        String runId,
        ExitMode exitMode,
        ExitSequenceMode sequenceMode,
        int batchLots,
        SafeExitState state,
        BigDecimal decisionRealMtm,
        int shortsTotal,
        int shortsCompleted,
        int longsTotal,
        int longsCompleted,
        List<String> stuckShorts,
        List<ChaserTaskSnapshot> activeChasers,
        String summary,
        Instant startedAt,
        Instant completedAt
) {
}
