package com.tradegrid.api;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.broker.paper.PaperScenario;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.execution.bucket.EntryBucketOrchestrator;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import com.tradegrid.mtm.IndexQuote;
import com.tradegrid.mtm.MarketIndexService;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.PositionExclusionRepository;
import com.tradegrid.risk.hedge.PositionExclusionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/paper")
public class PaperController {

    public record SeedPositionItem(
            @NotBlank String tradingSymbol,
            @NotBlank String product,
            @Min(1) int lots,
            boolean isShort,
            @NotNull BigDecimal averagePrice,
            BigDecimal realizedPnl
    ) {
    }

    public record SeedPositionsRequest(
            boolean resetExisting,
            @NotEmpty List<@Valid SeedPositionItem> positions
    ) {
    }

    public record ScenarioRequest(
            String tradingSymbol,
            @NotNull PaperScenario scenario
    ) {
    }

    public record SimulateRejectRequest(
            @NotBlank String tradingSymbol,
            boolean reject
    ) {
    }

    public record SeedOrderRequest(
            @NotBlank String tradingSymbol,
            @NotBlank String product,
            @NotNull OrderSide side,
            @Min(1) int lots,
            @NotNull BigDecimal limitPrice
    ) {
    }

    public record SimSettingsRequest(
            @Min(200) long tickIntervalMs,
            @Min(1) int maxTickStep
    ) {
    }

    public record SetPaperIndexPriceRequest(
            @NotBlank String underlying,
            @NotNull BigDecimal price,
            boolean pin
    ) {
    }

    private final PaperBrokerAdapter paperBrokerAdapter;
    private final DefaultInstrumentCatalog catalog;
    private final RealMtmEngine realMtmEngine;
    private final AuditService auditService;
    private final EntryBucketOrchestrator bucketOrchestrator;
    private final PositionExclusionRepository exclusionRepository;
    private final PositionExclusionService exclusionService;
    private final SafeExitOrchestrator safeExitOrchestrator;
    private final SmartLimitChaserService chaserService;
    private final MarketIndexService marketIndexService;

    public PaperController(
            PaperBrokerAdapter paperBrokerAdapter,
            DefaultInstrumentCatalog catalog,
            RealMtmEngine realMtmEngine,
            AuditService auditService,
            EntryBucketOrchestrator bucketOrchestrator,
            PositionExclusionRepository exclusionRepository,
            PositionExclusionService exclusionService,
            SafeExitOrchestrator safeExitOrchestrator,
            SmartLimitChaserService chaserService,
            MarketIndexService marketIndexService
    ) {
        this.paperBrokerAdapter = paperBrokerAdapter;
        this.catalog = catalog;
        this.realMtmEngine = realMtmEngine;
        this.auditService = auditService;
        this.bucketOrchestrator = bucketOrchestrator;
        this.exclusionRepository = exclusionRepository;
        this.exclusionService = exclusionService;
        this.safeExitOrchestrator = safeExitOrchestrator;
        this.chaserService = chaserService;
        this.marketIndexService = marketIndexService;
    }

    @GetMapping("/instruments")
    public Collection<Instrument> instruments() {
        return catalog.all();
    }

    @PostMapping("/positions")
    public Map<String, Object> seedPositions(@Valid @RequestBody SeedPositionsRequest request) {
        if (request.resetExisting()) {
            safeExitOrchestrator.abortAndDismissIfRunning("Paper positions reset by user");
            chaserService.cancelAllActive("Paper positions reset by user");
            paperBrokerAdapter.clearPositions();
        }
        for (SeedPositionItem item : request.positions()) {
            paperBrokerAdapter.seedPosition(
                    item.tradingSymbol(),
                    item.product(),
                    item.lots(),
                    item.isShort(),
                    item.averagePrice(),
                    item.realizedPnl()
            );
        }
        realMtmEngine.refreshPositions();
        auditService.log(
                AuditSeverity.INFO,
                "PAPER_SEED",
                "Seeded " + request.positions().size() + " paper position(s)"
        );
        return Map.of("seeded", request.positions().size());
    }

    @DeleteMapping("/positions")
    public Map<String, Object> clearPositions() {
        safeExitOrchestrator.abortAndDismissIfRunning("Paper positions cleared by user");
        chaserService.cancelAllActive("Paper positions cleared by user");
        paperBrokerAdapter.clearPositions();
        realMtmEngine.clearDepthCache();
        realMtmEngine.refreshPositions();
        auditService.log(AuditSeverity.INFO, "PAPER_SEED", "Cleared all paper positions");
        return Map.of("cleared", true);
    }

    @DeleteMapping("/history")
    public Map<String, Object> clearPaperHistory() {
        safeExitOrchestrator.abortAndDismissIfRunning("Paper trade cleared by user");
        chaserService.cancelAllActive("Paper trade cleared by user");
        paperBrokerAdapter.clearPositions();
        bucketOrchestrator.clearFinishedBuckets();
        exclusionRepository.deleteAll();
        exclusionService.loadFromPersistence();
        realMtmEngine.clearDepthCache();
        realMtmEngine.refreshPositions();
        auditService.log(AuditSeverity.INFO, "PAPER_HISTORY", "Cleared all temporary paper trade history");
        return Map.of("cleared", true);
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        return Map.of(
                "scenario", paperBrokerAdapter.getGlobalScenario(),
                "forceRejectSymbols", List.copyOf(paperBrokerAdapter.getForceRejectSymbols()),
                "tickIntervalMs", paperBrokerAdapter.getSimulatorTickIntervalMs(),
                "maxTickStep", paperBrokerAdapter.getSimulatorMaxTickStep()
        );
    }

    @PutMapping("/sim-settings")
    public Map<String, Object> updateSimSettings(@Valid @RequestBody SimSettingsRequest request) {
        paperBrokerAdapter.setSimulatorTickIntervalMs(request.tickIntervalMs());
        paperBrokerAdapter.setSimulatorMaxTickStep(request.maxTickStep());
        auditService.log(
                AuditSeverity.INFO,
                "PAPER_SCENARIO",
                "Simulator settings updated: tick=" + paperBrokerAdapter.getSimulatorTickIntervalMs()
                        + "ms, maxStep=±" + paperBrokerAdapter.getSimulatorMaxTickStep() + " tick(s)"
        );
        return Map.of(
                "tickIntervalMs", paperBrokerAdapter.getSimulatorTickIntervalMs(),
                "maxTickStep", paperBrokerAdapter.getSimulatorMaxTickStep()
        );
    }

    @PostMapping("/scenario")
    public Map<String, Object> setScenario(@Valid @RequestBody ScenarioRequest request) {
        paperBrokerAdapter.setScenario(request.tradingSymbol(), request.scenario());
        auditService.log(
                AuditSeverity.INFO,
                "PAPER_SCENARIO",
                "Paper depth scenario set to " + request.scenario()
                        + (request.tradingSymbol() != null && !request.tradingSymbol().isBlank()
                        ? " for " + request.tradingSymbol() : " (global)")
        );
        return Map.of("scenario", request.scenario());
    }

    @PostMapping("/simulate-reject")
    public Map<String, Object> simulateReject(@Valid @RequestBody SimulateRejectRequest request) {
        paperBrokerAdapter.setForceReject(request.tradingSymbol(), request.reject());
        auditService.log(
                AuditSeverity.WARN,
                "PAPER_SCENARIO",
                "Force reject for " + request.tradingSymbol() + " set to " + request.reject()
        );
        return Map.of("tradingSymbol", request.tradingSymbol(), "reject", request.reject());
    }

    @PostMapping("/orders")
    public Map<String, Object> seedOrder(@Valid @RequestBody SeedOrderRequest request) {
        Instrument inst = catalog.findBySymbol(request.tradingSymbol())
                .orElseThrow(() -> new IllegalArgumentException("Unsupported instrument: " + request.tradingSymbol()));
        int qty = request.lots() * Math.max(1, inst.lotSize());
        String orderId = paperBrokerAdapter.placeOrder(new OrderRequest(
                inst.tradingSymbol(),
                inst.exchange(),
                ProductType.valueOf(request.product()),
                request.side(),
                OrderType.LIMIT,
                request.limitPrice(),
                qty,
                "BROKER-SIM"
        ));
        realMtmEngine.refreshPositions();
        auditService.log(
                AuditSeverity.INFO,
                "PAPER_SEED",
                "Seeded simulated broker order " + orderId + ": " + request.side() + " "
                        + request.lots() + "L " + inst.tradingSymbol() + " @ ₹" + request.limitPrice()
        );
        return Map.of("orderId", orderId);
    }

    @PostMapping("/index-price")
    public IndexQuote setPaperIndexPrice(@Valid @RequestBody SetPaperIndexPriceRequest request) {
        IndexQuote quote = marketIndexService.setPaperIndexPrice(request.underlying(), request.price(), request.pin());
        auditService.log(
                AuditSeverity.INFO,
                "PAPER_SCENARIO",
                "Paper index price set: " + quote.label() + " = " + quote.lastPrice() + (request.pin() ? " (pinned)" : "")
        );
        return quote;
    }
}
