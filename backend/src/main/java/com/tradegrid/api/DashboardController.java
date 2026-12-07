package com.tradegrid.api;

import com.tradegrid.audit.AuditService;
import com.tradegrid.domain.AuditEvent;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.bucket.EntryBucketOrchestrator;
import com.tradegrid.execution.bucket.EntryBucketSnapshot;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import com.tradegrid.mtm.IndexQuote;
import com.tradegrid.mtm.MarketIndexService;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.risk.GlobalRiskEvaluator;
import com.tradegrid.risk.RiskStatusSnapshot;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {

    public record DashboardSnapshotResponse(
            MtmSnapshot mtm,
            List<AuditEvent> auditEvents,
            SafeExitRunSnapshot safeExitRun,
            RiskStatusSnapshot riskStatus,
            List<EntryBucketSnapshot> buckets,
            List<IndexQuote> indices
    ) {
    }

    private final RealMtmEngine realMtmEngine;
    private final AuditService auditService;
    private final SafeExitOrchestrator safeExitOrchestrator;
    private final GlobalRiskEvaluator riskEvaluator;
    private final EntryBucketOrchestrator bucketOrchestrator;
    private final MarketIndexService marketIndexService;

    public DashboardController(
            RealMtmEngine realMtmEngine,
            AuditService auditService,
            SafeExitOrchestrator safeExitOrchestrator,
            GlobalRiskEvaluator riskEvaluator,
            EntryBucketOrchestrator bucketOrchestrator,
            MarketIndexService marketIndexService
    ) {
        this.realMtmEngine = realMtmEngine;
        this.auditService = auditService;
        this.safeExitOrchestrator = safeExitOrchestrator;
        this.riskEvaluator = riskEvaluator;
        this.bucketOrchestrator = bucketOrchestrator;
        this.marketIndexService = marketIndexService;
    }

    @GetMapping("/snapshot")
    public DashboardSnapshotResponse snapshot() {
        return new DashboardSnapshotResponse(
                realMtmEngine.evaluateSnapshot(),
                auditService.recent(100),
                safeExitOrchestrator.getLatestRun(),
                riskEvaluator.getLatestStatus(),
                bucketOrchestrator.listBuckets(),
                marketIndexService.getQuotes()
        );
    }

    @PostMapping("/refresh")
    public DashboardSnapshotResponse refresh() {
        realMtmEngine.refreshPositions();
        marketIndexService.refreshOnce();
        return snapshot();
    }

    @DeleteMapping("/audit-events")
    public Map<String, Object> clearAuditEvents() {
        int cleared = auditService.clearAll();
        return Map.of("cleared", cleared);
    }
}
