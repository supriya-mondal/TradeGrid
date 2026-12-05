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
class LockAndTrailTest {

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
    void activatesLockTrailsUpAndTriggersGracefulExitOnFloorBreach() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        PositionExclusionService exclusionService = new PositionExclusionService(
                exclusionRepository, new HedgeMatcher(), auditService
        );
        when(realMtmEngine.evaluateSnapshot()).thenReturn(snapshot(BigDecimal.ZERO, clock.instant()));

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
                false, new BigDecimal("50000.00"),
                false, new BigDecimal("-15000.00"),
                true, new BigDecimal("30000.00"), new BigDecimal("27500.00"),
                new BigDecimal("2000.00"), new BigDecimal("2000.00"),
                null, null,
                500L, true, true, RiskPolicyState.ARMED, null, null
        );
        evaluator.updatePolicy(policy);

        // Reach +30,000 and hold for 500ms -> LOCKED with floor 27,500
        evaluator.evaluate(snapshot(new BigDecimal("30000.00"), clock.instant()));
        clock.advanceMillis(500);
        RiskStatusSnapshot locked = evaluator.evaluate(snapshot(new BigDecimal("30100.00"), clock.instant()));
        assertThat(locked.effectiveState()).isEqualTo(RiskPolicyState.LOCKED);
        assertThat(locked.policy().currentLockFloor()).isEqualByComparingTo("27500.00");

        // Climb to +34,500 -> excess 4,500 / 2,000 = 2 steps -> floor trails to 27,500 + 4,000 = 31,500
        clock.advanceMillis(200);
        RiskStatusSnapshot trailed = evaluator.evaluate(snapshot(new BigDecimal("34500.00"), clock.instant()));
        assertThat(trailed.policy().currentLockFloor()).isEqualByComparingTo("31500.00");
        verifyNoInteractions(safeExitOrchestrator);

        // Drop to +31,400 (below 31,500 floor) for 500ms -> Graceful Safe Exit
        clock.advanceMillis(100);
        evaluator.evaluate(snapshot(new BigDecimal("31400.00"), clock.instant()));
        clock.advanceMillis(500);
        RiskStatusSnapshot triggered = evaluator.evaluate(snapshot(new BigDecimal("31400.00"), clock.instant()));

        assertThat(triggered.effectiveState()).isEqualTo(RiskPolicyState.TRIGGERED_DISARMED);
        assertThat(triggered.policy().armed()).isFalse();
        verify(safeExitOrchestrator, times(1)).triggerSafeExit(ExitMode.GRACEFUL, null, null);
    }

    private static MtmSnapshot snapshot(BigDecimal pnl, Instant now) {
        ManagedPosition pos = new ManagedPosition(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML, 100001L,
                "NIFTY", new BigDecimal("26000"), LocalDate.of(2026, 12, 10), OptionType.CE,
                75, -75, 1, PositionType.SHORT,
                new BigDecimal("120.00"), new BigDecimal("100.00"), pnl, BigDecimal.ZERO,
                false, false, false, false, now
        );
        return new MtmSnapshot(
                ExecutionMode.PAPER, true, false, SessionStatus.ACTIVE,
                pnl, BigDecimal.ZERO,
                new FeedHealthStatus(true, "LIVE", List.of(), List.of()),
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
