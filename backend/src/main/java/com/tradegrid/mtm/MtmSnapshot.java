package com.tradegrid.mtm;

import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.ManagedPosition;
import com.tradegrid.domain.SessionStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record MtmSnapshot(
        ExecutionMode mode,
        FeedSource feedSource,
        boolean marketOpen,
        boolean brokerConnected,
        boolean kiteConnected,
        SessionStatus sessionStatus,
        BigDecimal totalRealMtm,
        BigDecimal totalRealizedPnl,
        FeedHealthStatus feedHealth,
        List<ManagedPosition> positions,
        List<ManagedPosition> closedPositions,
        Instant evaluatedAt
) {
    public MtmSnapshot(
            ExecutionMode mode,
            boolean brokerConnected,
            boolean kiteConnected,
            SessionStatus sessionStatus,
            BigDecimal totalRealMtm,
            BigDecimal totalRealizedPnl,
            FeedHealthStatus feedHealth,
            List<ManagedPosition> positions,
            List<ManagedPosition> closedPositions,
            Instant evaluatedAt
    ) {
        this(mode, FeedSource.SIMULATOR, true, brokerConnected, kiteConnected, sessionStatus,
                totalRealMtm, totalRealizedPnl, feedHealth, positions, closedPositions, evaluatedAt);
    }

    public MtmSnapshot(
            ExecutionMode mode,
            boolean brokerConnected,
            boolean kiteConnected,
            SessionStatus sessionStatus,
            BigDecimal totalRealMtm,
            BigDecimal totalRealizedPnl,
            FeedHealthStatus feedHealth,
            List<ManagedPosition> positions,
            Instant evaluatedAt
    ) {
        this(mode, FeedSource.SIMULATOR, true, brokerConnected, kiteConnected, sessionStatus,
                totalRealMtm, totalRealizedPnl, feedHealth, positions, List.of(), evaluatedAt);
    }
}
