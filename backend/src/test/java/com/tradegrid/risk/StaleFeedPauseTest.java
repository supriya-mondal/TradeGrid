package com.tradegrid.risk;

import com.tradegrid.audit.AuditService;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.ManagedPosition;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.PositionType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.SessionStatus;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import com.tradegrid.mtm.FeedHealthStatus;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.PositionExclusionRepository;
import com.tradegrid.persistence.RiskPolicyRepository;
import com.tradegrid.persistence.SessionStateRepository;
import com.tradegrid.risk.hedge.HedgeMatcher;
import com.tradegrid.risk.hedge.PositionExclusionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StaleFeedPauseTest {

    @Mock
    private RiskPolicyRepository riskPolicyRepository;
    @Mock
    private SessionStateRepository sessionStateRepository;
    @Mock
    private PositionExclusionRepository exclusionRepository;
    @Mock
    private RealMtmEngine realMtmEngine;
    @Mock
    private SafeExitOrchestrator safeExitOrchestrator;
    @Mock
    private AuditService auditService;

    @Test
    void pausesTriggersDuringStaleFeedAndResumesAfterFreshTicksArrive() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        PositionExclusionService exclusionService = new PositionExclusionService(
                exclusionRepository, new HedgeMatcher(), auditService
        );
        when(realMtmEngine.evaluateSnapshot()).thenReturn(snapshot(BigDecimal.ZERO, false, clock.instant()));

        GlobalRiskEvaluator evaluator = new GlobalRiskEvaluator(
                riskPolicyRepository,
                sessionStateRepository,
                exclusionService,
                realMtmEngine,
                safeExitOrchestrator,
                auditService,
                clock
        );

        GlobalRiskPolicy policy = new GlobalRiskPolicy(
                false, new BigDecimal("30000.00"),
                true, new BigDecimal("-15000.00"),
                false, new BigDecimal("30000.00"), new BigDecimal("27500.00"),
                new BigDecimal("2000.00"), new BigDecimal("2000.00"),
                null, null,
                500L, true, true, RiskPolicyState.ARMED, null, null
        );
        evaluator.updatePolicy(policy);

        // Stale feed during loss breach -> must pause and NOT fire
        RiskStatusSnapshot paused = evaluator.evaluate(snapshot(new BigDecimal("-20000.00"), true, clock.instant()));
        assertThat(paused.effectiveState()).isEqualTo(RiskPolicyState.PAUSED_STALE_FEED);

        clock.advanceMillis(1000);
        evaluator.evaluate(snapshot(new BigDecimal("-20000.00"), true, clock.instant()));
        verifyNoInteractions(safeExitOrchestrator);

        // Fresh ticks arrive with breach sustained for 500ms -> fires Emergency Safe Exit
        clock.advanceMillis(100);
        RiskStatusSnapshot resumed = evaluator.evaluate(snapshot(new BigDecimal("-20000.00"), false, clock.instant()));
        assertThat(resumed.effectiveState()).isEqualTo(RiskPolicyState.ARMED);

        clock.advanceMillis(500);
        RiskStatusSnapshot triggered = evaluator.evaluate(snapshot(new BigDecimal("-20000.00"), false, clock.instant()));
        assertThat(triggered.effectiveState()).isEqualTo(RiskPolicyState.TRIGGERED_DISARMED);
        verify(safeExitOrchestrator, times(1)).triggerSafeExit(ExitMode.EMERGENCY, null, null);
    }

    private static MtmSnapshot snapshot(BigDecimal pnl, boolean stale, Instant now) {
        ManagedPosition pos = new ManagedPosition(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML, 100001L,
                "NIFTY", new BigDecimal("26000"), LocalDate.of(2026, 12, 10), OptionType.CE,
                75, -75, 1, PositionType.SHORT,
                new BigDecimal("120.00"), new BigDecimal("140.00"), pnl, BigDecimal.ZERO,
                false, false, stale, false, now
        );
        return new MtmSnapshot(
                ExecutionMode.PAPER, true, false, SessionStatus.ACTIVE,
                pnl, BigDecimal.ZERO,
                new FeedHealthStatus(!stale, stale ? "FEED_STALE" : "LIVE",
                        stale ? List.of("NIFTY26000CE") : List.of(), List.of()),
                List.of(pos), now
        );
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceMillis(long ms) {
            this.current = this.current.plusMillis(ms);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }
}
