package com.tradegrid.api;

import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.domain.SessionStatus;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.SessionStateRepository;
import com.tradegrid.recovery.StartupReconciler;
import com.tradegrid.risk.GlobalRiskEvaluator;
import com.tradegrid.risk.GlobalRiskPolicy;
import com.tradegrid.risk.RiskStatusSnapshot;
import com.tradegrid.risk.hedge.ExclusionUpdateResult;
import com.tradegrid.risk.hedge.PositionExclusionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class RiskController {

    public record ExcludePositionRequest(
            boolean excluded,
            Boolean allowNakedOverride
    ) {
    }

    public record ExcludePositionResponse(
            ExclusionUpdateResult exclusion,
            RiskStatusSnapshot riskStatus
    ) {
    }

    public record AutoLockHedgeResponse(
            List<String> lockedSymbols,
            RiskStatusSnapshot riskStatus
    ) {
    }

    private final GlobalRiskEvaluator riskEvaluator;
    private final PositionExclusionService exclusionService;
    private final BrokerRouter brokerRouter;
    private final ScopeFilter scopeFilter;
    private final RealMtmEngine realMtmEngine;
    private final SessionStateRepository sessionStateRepository;

    public RiskController(
            GlobalRiskEvaluator riskEvaluator,
            PositionExclusionService exclusionService,
            BrokerRouter brokerRouter,
            ScopeFilter scopeFilter,
            RealMtmEngine realMtmEngine,
            SessionStateRepository sessionStateRepository
    ) {
        this.riskEvaluator = riskEvaluator;
        this.exclusionService = exclusionService;
        this.brokerRouter = brokerRouter;
        this.scopeFilter = scopeFilter;
        this.realMtmEngine = realMtmEngine;
        this.sessionStateRepository = sessionStateRepository;
    }

    @GetMapping("/risk/policy")
    public RiskStatusSnapshot getRiskPolicy() {
        return riskEvaluator.getLatestStatus();
    }

    @PutMapping("/risk/policy")
    public RiskStatusSnapshot updateRiskPolicy(@RequestBody GlobalRiskPolicy policy) {
        return riskEvaluator.updatePolicy(policy);
    }

    @PostMapping("/risk/resume")
    public RiskStatusSnapshot resumeRisk() {
        realMtmEngine.setSessionStatus(SessionStatus.ACTIVE);
        sessionStateRepository.put(StartupReconciler.KEY_SESSION_STATUS, SessionStatus.ACTIVE.name());
        return riskEvaluator.resumeFromRecovery();
    }

    @PutMapping("/positions/{symbol}/exclude")
    public ExcludePositionResponse excludePosition(
            @PathVariable String symbol,
            @RequestBody ExcludePositionRequest request
    ) {
        List<BrokerPosition> openPositions = brokerRouter.activeAdapter().fetchOpenPositions().stream()
                .filter(scopeFilter::isManagedPosition)
                .filter(p -> p.netQty() != 0)
                .toList();
        ExclusionUpdateResult result = exclusionService.setExclusion(
                symbol,
                request.excluded(),
                request.allowNakedOverride(),
                openPositions
        );
        RiskStatusSnapshot status = riskEvaluator.evaluate(realMtmEngine.evaluateSnapshot());
        return new ExcludePositionResponse(result, status);
    }

    @PostMapping("/positions/{symbol}/auto-lock-hedge")
    public AutoLockHedgeResponse autoLockHedge(@PathVariable String symbol) {
        List<BrokerPosition> openPositions = brokerRouter.activeAdapter().fetchOpenPositions().stream()
                .filter(scopeFilter::isManagedPosition)
                .filter(p -> p.netQty() != 0)
                .toList();
        List<String> locked = exclusionService.autoLockMatchingHedges(symbol, openPositions);
        RiskStatusSnapshot status = riskEvaluator.evaluate(realMtmEngine.evaluateSnapshot());
        return new AutoLockHedgeResponse(locked, status);
    }
}
