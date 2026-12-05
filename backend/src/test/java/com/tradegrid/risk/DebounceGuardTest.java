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
class DebounceGuardTest {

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
    void ignoresTransientBreachUnderDebounceThenTriggersEmergencyOnceAndLatchesDisarmed() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        PositionExclusionService exclusionService = new PositionExclusionService(
                exclusionRepository, new HedgeMatcher(), auditService
        );
        when(realMtmEngine.evaluateSnapshot()).thenReturn(snapshot(new BigDecimal("0.00"), clock.instant()));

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

        // Breach at t=0
        evaluator.evaluate(snapshot(new BigDecimal("-16000.00"), clock.instant()));
        // Still breached at t=400ms (< 500ms)
        clock.advanceMillis(400);
        RiskStatusSnapshot mid = evaluator.evaluate(snapshot(new BigDecimal("-16500.00"), clock.instant()));
        assertThat(mid.effectiveState()).isEqualTo(RiskPolicyState.ARMED);
        assertThat(mid.activeBreachType()).isEqualTo(RiskTriggerType.LOSS_LIMIT);
        assertThat(mid.activeBreachElapsedMs()).isEqualTo(400L);
        verifyNoInteractions(safeExitOrchestrator);

        // Recover above loss limit at t=450ms -> debounce must reset
        clock.advanceMillis(50);
        RiskStatusSnapshot recovered = evaluator.evaluate(snapshot(new BigDecimal("-12000.00"), clock.instant()));
        assertThat(recovered.activeBreachType()).isNull();
        assertThat(recovered.activeBreachElapsedMs()).isZero();
        verifyNoInteractions(safeExitOrchestrator);

        // New breach at t=500ms
        clock.advanceMillis(50);
        evaluator.evaluate(snapshot(new BigDecimal("-15000.00"), clock.instant()));
        // Sustained 500ms -> t=1000ms -> Emergency Safe Exit triggers once and latches
        clock.advanceMillis(500);
        RiskStatusSnapshot triggered = evaluator.evaluate(snapshot(new BigDecimal("-15500.00"), clock.instant()));

        assertThat(triggered.effectiveState()).isEqualTo(RiskPolicyState.TRIGGERED_DISARMED);
        assertThat(triggered.policy().armed()).isFalse();
        verify(safeExitOrchestrator, times(1)).triggerSafeExit(ExitMode.EMERGENCY, null, null);

        // Further sustained breaches while latched must never re-fire
        clock.advanceMillis(1000);
        evaluator.evaluate(snapshot(new BigDecimal("-25000.00"), clock.instant()));
        verify(safeExitOrchestrator, times(1)).triggerSafeExit(ExitMode.EMERGENCY, null, null);
    }

    private static MtmSnapshot snapshot(BigDecimal pnl, Instant now) {
        ManagedPosition pos = new ManagedPosition(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML, 100001L,
                "NIFTY", new BigDecimal("26000"), LocalDate.of(2026, 12, 10), OptionType.CE,
                75, -75, 1, PositionType.SHORT,
                new BigDecimal("120.00"), new BigDecimal("125.00"), pnl, BigDecimal.ZERO,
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
