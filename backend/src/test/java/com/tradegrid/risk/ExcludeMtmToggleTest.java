package com.tradegrid.risk;

import com.tradegrid.audit.AuditService;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.ManagedPosition;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.PositionType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.SessionStatus;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ExcludeMtmToggleTest {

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
    void computesEvaluatedMtmWithAndWithoutExcludedPositions() {
        Clock clock = Clock.systemUTC();
        PositionExclusionService exclusionService = new PositionExclusionService(
                exclusionRepository, new HedgeMatcher(), auditService
        );
        exclusionService.setExclusion("NIFTY26000CE", true, false, List.of());

        MtmSnapshot snap = snapshot(new BigDecimal("10000.00"), new BigDecimal("5000.00"), clock.instant());
        when(realMtmEngine.evaluateSnapshot()).thenReturn(snap);

        GlobalRiskEvaluator evaluator = new GlobalRiskEvaluator(
                riskPolicyRepository,
                sessionStateRepository,
                exclusionService,
                realMtmEngine,
                safeExitOrchestrator,
                auditService,
                clock
        );

        // Toggle ON (default): evaluatedMtm = 10,000 (excluded) + 5,000 (eligible) = 15,000
        GlobalRiskPolicy includeOn = new GlobalRiskPolicy(
                true, new BigDecimal("50000.00"),
                false, new BigDecimal("-15000.00"),
                false, new BigDecimal("30000.00"), new BigDecimal("27500.00"),
                new BigDecimal("2000.00"), new BigDecimal("2000.00"),
                null, null,
                500L, true, true, RiskPolicyState.ARMED, null, null
        );
        RiskStatusSnapshot onStatus = evaluator.updatePolicy(includeOn);
        assertThat(onStatus.excludedRealMtm()).isEqualByComparingTo("10000.00");
        assertThat(onStatus.eligibleRealMtm()).isEqualByComparingTo("5000.00");
        assertThat(onStatus.evaluatedMtm()).isEqualByComparingTo("15000.00");

        // Toggle OFF: evaluatedMtm = 5,000 (eligible only)
        GlobalRiskPolicy includeOff = new GlobalRiskPolicy(
                true, new BigDecimal("50000.00"),
                false, new BigDecimal("-15000.00"),
                false, new BigDecimal("30000.00"), new BigDecimal("27500.00"),
                new BigDecimal("2000.00"), new BigDecimal("2000.00"),
                null, null,
                500L, false, true, RiskPolicyState.ARMED, null, null
        );
        RiskStatusSnapshot offStatus = evaluator.updatePolicy(includeOff);
        assertThat(offStatus.excludedRealMtm()).isEqualByComparingTo("10000.00");
        assertThat(offStatus.eligibleRealMtm()).isEqualByComparingTo("5000.00");
        assertThat(offStatus.evaluatedMtm()).isEqualByComparingTo("5000.00");
    }

    private static MtmSnapshot snapshot(BigDecimal excludedPnl, BigDecimal eligiblePnl, Instant now) {
        ManagedPosition excludedPos = new ManagedPosition(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML, 100001L,
                "NIFTY", new BigDecimal("26000"), LocalDate.of(2026, 12, 10), OptionType.CE,
                75, -75, 1, PositionType.SHORT,
                new BigDecimal("120.00"), new BigDecimal("100.00"), excludedPnl, BigDecimal.ZERO,
                false, false, false, false, now
        );
        ManagedPosition eligiblePos = new ManagedPosition(
                "NIFTY25500PE", Exchange.NFO, ProductType.NRML, 100003L,
                "NIFTY", new BigDecimal("25500"), LocalDate.of(2026, 12, 10), OptionType.PE,
                75, -75, 1, PositionType.SHORT,
                new BigDecimal("90.00"), new BigDecimal("80.00"), eligiblePnl, BigDecimal.ZERO,
                false, false, false, false, now
        );
        return new MtmSnapshot(
                ExecutionMode.PAPER, true, false, SessionStatus.ACTIVE,
                excludedPnl.add(eligiblePnl), BigDecimal.ZERO,
                new FeedHealthStatus(true, "LIVE", List.of(), List.of()),
                List.of(excludedPos, eligiblePos), now
        );
    }
}
