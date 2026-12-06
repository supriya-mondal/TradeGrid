package com.tradegrid.api;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.bucket.EntryBucketOrchestrator;
import com.tradegrid.execution.bucket.EntryBucketSnapshot;
import com.tradegrid.execution.bucket.ExecutionWaveSnapshot;
import com.tradegrid.execution.bucket.WaveLegSlice;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import com.tradegrid.execution.chaser.ChaserTask;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.RealMtmEngine;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    public record DepthRow(
            BigDecimal price,
            int quantity,
            int lots,
            int orders
    ) {
    }

    public record OpenOrderDepthView(
            String orderId,
            String tradingSymbol,
            String exchange,
            String product,
            String side,
            String orderType,
            BigDecimal price,
            int quantity,
            int filledQty,
            int remainingQty,
            int lotSize,
            int lots,
            String underlying,
            BigDecimal strike,
            LocalDate expiry,
            String optionType,
            BigDecimal tickSize,
            int maxLotsPerOrder,
            String status,
            String statusMessage,
            Instant placedAt,
            String source,
            String bucketId,
            String waveLegId,
            List<DepthRow> bids,
            List<DepthRow> asks,
            int totalBidLots,
            int totalAskLots,
            BigDecimal bestBid,
            BigDecimal bestAsk,
            BigDecimal ltp,
            Instant lastTickAt
    ) {
    }

    public record ModifyOrderRequest(
            BigDecimal price,
            Integer lots
    ) {
    }

    private final BrokerRouter brokerRouter;
    private final PaperBrokerAdapter paperBrokerAdapter;
    private final RealMtmEngine realMtmEngine;
    private final ChaserPriceCalculator priceCalculator;
    private final BrokerRateLimiter rateLimiter;
    private final AuditService auditService;
    private final EntryBucketOrchestrator bucketOrchestrator;
    private final SmartLimitChaserService chaserService;

    public OrderController(
            BrokerRouter brokerRouter,
            PaperBrokerAdapter paperBrokerAdapter,
            RealMtmEngine realMtmEngine,
            ChaserPriceCalculator priceCalculator,
            BrokerRateLimiter rateLimiter,
            AuditService auditService,
            EntryBucketOrchestrator bucketOrchestrator,
            SmartLimitChaserService chaserService
    ) {
        this.brokerRouter = brokerRouter;
        this.paperBrokerAdapter = paperBrokerAdapter;
        this.realMtmEngine = realMtmEngine;
        this.priceCalculator = priceCalculator;
        this.rateLimiter = rateLimiter;
        this.auditService = auditService;
        this.bucketOrchestrator = bucketOrchestrator;
        this.chaserService = chaserService;
    }

    @GetMapping("/open")
    public List<OpenOrderDepthView> openOrders() {
        BrokerAdapter broker = brokerRouter.activeAdapter();
        List<BrokerOrder> openOrders = broker.fetchOpenOrders();
        if (openOrders.isEmpty()) {
            return List.of();
        }

        Set<Long> tokens = new LinkedHashSet<>();
        for (BrokerOrder order : openOrders) {
            broker.findInstrument(order.tradingSymbol()).ifPresent(inst -> tokens.add(inst.token()));
        }
        if (!tokens.isEmpty()) {
            broker.subscribeDepth(tokens);
        }

        Map<String, BucketSliceRef> bucketRefs = indexBucketOrders();
        return openOrders.stream()
                .map(order -> toView(order, broker, bucketRefs.get(order.orderId())))
                .toList();
    }

    @PostMapping("/{orderId}/chase")
    public Map<String, Object> chaseOrder(@PathVariable String orderId) {
        BrokerAdapter broker = brokerRouter.activeAdapter();
        BrokerOrder existing = broker.fetchOrder(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown order: " + orderId));
        if (existing.status() != OrderStatus.OPEN) {
            throw new IllegalStateException("Order " + orderId + " is not OPEN (status=" + existing.status() + ")");
        }

        BucketSliceRef bucketRef = indexBucketOrders().get(orderId);
        if (bucketRef != null) {
            boolean triggered = bucketOrchestrator.chaseLeg(bucketRef.bucketId(), bucketRef.waveLegId());
            return Map.of("orderId", orderId, "mode", "BUCKET_CHASE", "triggered", triggered);
        }

        Instrument inst = broker.findInstrument(existing.tradingSymbol())
                .orElseThrow(() -> new IllegalStateException("Unknown instrument: " + existing.tradingSymbol()));
        auditService.log(
                AuditSeverity.INFO,
                "MANUAL_ORDER",
                "Chase Now started for broker order " + orderId + " (" + existing.tradingSymbol() + ")"
        );
        Thread.ofVirtual().name("manual-chase-" + orderId).start(() -> runDirectChase(orderId, existing, inst, broker));
        return Map.of("orderId", orderId, "mode", "DIRECT_CHASE", "triggered", true);
    }

    @PutMapping("/{orderId}")
    public Map<String, Object> modifyOrder(
            @PathVariable String orderId,
            @RequestBody ModifyOrderRequest request
    ) {
        if (request == null || request.price() == null || request.price().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("price must be > 0");
        }
        BrokerAdapter broker = brokerRouter.activeAdapter();
        BrokerOrder existing = broker.fetchOrder(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown order: " + orderId));
        if (existing.status() != OrderStatus.OPEN) {
            throw new IllegalStateException("Order " + orderId + " is not OPEN (status=" + existing.status() + ")");
        }

        Instrument inst = broker.findInstrument(existing.tradingSymbol()).orElse(null);
        BigDecimal tickSize = inst != null && inst.tickSize() != null
                ? inst.tickSize()
                : TradeGridConstants.TICK_SIZE;
        int lotSize = inst != null ? Math.max(1, inst.lotSize()) : 1;
        int freezeQty = inst != null ? inst.freezeQty() : TradeGridConstants.freezeLimitFor(existing.tradingSymbol());
        int maxOrderQty = TradeGridConstants.maxOrderQty(lotSize, freezeQty);

        BigDecimal roundedPrice = priceCalculator.roundToTick(request.price(), tickSize);
        if (inst != null && inst.lowerCircuit() != null && inst.lowerCircuit().compareTo(BigDecimal.ZERO) > 0
                && roundedPrice.compareTo(inst.lowerCircuit()) < 0) {
            roundedPrice = priceCalculator.roundToTick(inst.lowerCircuit(), tickSize);
        }
        if (inst != null && inst.upperCircuit() != null && inst.upperCircuit().compareTo(BigDecimal.ZERO) > 0
                && roundedPrice.compareTo(inst.upperCircuit()) > 0) {
            roundedPrice = priceCalculator.roundToTick(inst.upperCircuit(), tickSize);
        }

        int newQty = existing.quantity();
        if (request.lots() != null) {
            if (request.lots() < 1) {
                throw new IllegalArgumentException("lots must be >= 1");
            }
            newQty = request.lots() * lotSize;
            if (newQty <= existing.filledQty()) {
                throw new IllegalArgumentException(
                        "New quantity (" + newQty + ") must exceed filled quantity (" + existing.filledQty() + ")");
            }
            if (newQty > maxOrderQty) {
                throw new IllegalArgumentException(
                        "Quantity " + newQty + " exceeds freeze limit (" + maxOrderQty + " / " + (maxOrderQty / lotSize) + "L)");
            }
        }

        rateLimiter.acquire();
        broker.modifyOrder(orderId, roundedPrice, newQty);
        chaserService.notifyManualModify(orderId, roundedPrice);
        auditService.log(
                AuditSeverity.INFO,
                "MANUAL_ORDER",
                "Modified " + existing.side() + " " + existing.tradingSymbol()
                        + " (" + orderId + ") to ₹" + roundedPrice + " × " + newQty + " qty"
        );
        realMtmEngine.refreshPositions();

        BrokerOrder updated = broker.fetchOrder(orderId).orElse(existing);
        return Map.of(
                "orderId", updated.orderId(),
                "price", updated.price(),
                "quantity", updated.quantity(),
                "status", updated.status().name(),
                "statusMessage", updated.statusMessage() != null ? updated.statusMessage() : ""
        );
    }

    @DeleteMapping("/{orderId}")
    public Map<String, Object> cancelOrder(@PathVariable String orderId) {
        BrokerAdapter broker = brokerRouter.activeAdapter();
        BrokerOrder existing = broker.fetchOrder(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown order: " + orderId));
        if (existing.status() == OrderStatus.OPEN) {
            rateLimiter.acquire();
            broker.cancelOrder(orderId);
            chaserService.cancelByOrderId(orderId, "Cancelled manually from Orders page");
            auditService.log(
                    AuditSeverity.INFO,
                    "MANUAL_ORDER",
                    "Cancelled order " + orderId + " (" + existing.tradingSymbol() + ")"
            );
            realMtmEngine.refreshPositions();
        }
        return Map.of("orderId", orderId, "cancelled", true);
    }

    private record BucketSliceRef(String bucketId, String waveLegId) {
    }

    private Map<String, BucketSliceRef> indexBucketOrders() {
        Map<String, BucketSliceRef> refs = new java.util.HashMap<>();
        for (EntryBucketSnapshot bucket : bucketOrchestrator.listBuckets()) {
            for (ExecutionWaveSnapshot wave : bucket.waves()) {
                for (WaveLegSlice slice : wave.legs()) {
                    if (slice.orderId() != null && !slice.orderId().isBlank()) {
                        refs.put(slice.orderId(), new BucketSliceRef(bucket.bucketId(), slice.waveLegId()));
                    }
                }
            }
        }
        return refs;
    }

    private void runDirectChase(String orderId, BrokerOrder existing, Instrument inst, BrokerAdapter broker) {
        try {
            rateLimiter.acquire();
            broker.cancelOrder(orderId);
        } catch (RuntimeException ignored) {
        }
        long deadline = System.currentTimeMillis() + 2000L;
        BrokerOrder latest = existing;
        while (System.currentTimeMillis() < deadline) {
            latest = broker.fetchOrder(orderId).orElse(latest);
            if (latest.status() != OrderStatus.OPEN) {
                break;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int remaining = Math.max(0, existing.quantity() - latest.filledQty());
        if (remaining <= 0) {
            realMtmEngine.refreshPositions();
            return;
        }
        ChaserProfile profile = existing.side() == OrderSide.BUY
                ? ChaserProfile.ENTRY_BUY
                : ChaserProfile.ENTRY_SELL;
        int maxOrderQty = TradeGridConstants.maxOrderQty(inst.lotSize(), inst.freezeQty());
        while (remaining > 0) {
            int sliceQty = Math.min(remaining, maxOrderQty);
            ChaserTask task = chaserService.createTask(
                    "ORD-" + orderId,
                    inst,
                    existing.product(),
                    profile,
                    ExitMode.GRACEFUL,
                    sliceQty,
                    broker
            );
            chaserService.runToCompletion(task, null);
            remaining -= sliceQty;
        }
        realMtmEngine.refreshPositions();
    }

    private OpenOrderDepthView toView(BrokerOrder order, BrokerAdapter broker, BucketSliceRef bucketRef) {
        Instrument inst = broker.findInstrument(order.tradingSymbol()).orElse(null);
        int lotSize = inst != null ? Math.max(1, inst.lotSize()) : 1;
        int freezeQty = inst != null ? inst.freezeQty() : 1800;
        int maxLotsPerOrder = Math.max(1, TradeGridConstants.maxOrderQty(lotSize, freezeQty) / lotSize);

        OrderBookSnapshot depth = inst != null
                ? realMtmEngine.getLatestDepth(inst.token()).orElse(null)
                : null;
        if (depth == null && inst != null && brokerRouter.getMode() == ExecutionMode.PAPER) {
            depth = paperBrokerAdapter.getOrInitQuote(inst);
        }

        List<DepthRow> bidRows = mapDepthRows(depth != null ? depth.bids() : List.of(), lotSize);
        List<DepthRow> askRows = mapDepthRows(depth != null ? depth.asks() : List.of(), lotSize);
        int totalBidLots = bidRows.stream().mapToInt(DepthRow::lots).sum();
        int totalAskLots = askRows.stream().mapToInt(DepthRow::lots).sum();

        BigDecimal bestBid = priceCalculator.extractBestBid(depth);
        BigDecimal bestAsk = priceCalculator.extractBestAsk(depth);
        BigDecimal ltp = depth != null ? depth.ltp() : null;
        String source = chaserService.findActiveTaskByOrderId(order.orderId())
                .map(task -> task.getRunId() != null && task.getRunId().startsWith("EXIT-") ? "SAFE_EXIT" : "CHASER")
                .orElse(bucketRef != null ? "BUCKET" : "BROKER");

        return new OpenOrderDepthView(
                order.orderId(),
                order.tradingSymbol(),
                order.exchange().name(),
                order.product().name(),
                order.side().name(),
                order.orderType().name(),
                order.price(),
                order.quantity(),
                order.filledQty(),
                Math.max(0, order.quantity() - order.filledQty()),
                lotSize,
                Math.max(1, order.quantity() / lotSize),
                inst != null ? inst.underlying() : null,
                inst != null ? inst.strike() : null,
                inst != null ? inst.expiry() : null,
                inst != null && inst.optionType() != null ? inst.optionType().name() : null,
                inst != null && inst.tickSize() != null ? inst.tickSize() : TradeGridConstants.TICK_SIZE,
                maxLotsPerOrder,
                order.status().name(),
                order.statusMessage(),
                order.placedAt(),
                source,
                bucketRef != null ? bucketRef.bucketId() : null,
                bucketRef != null ? bucketRef.waveLegId() : null,
                bidRows,
                askRows,
                totalBidLots,
                totalAskLots,
                bestBid,
                bestAsk,
                ltp,
                depth != null ? depth.lastTickAt() : null
        );
    }

    private static List<DepthRow> mapDepthRows(List<DepthLevel> levels, int lotSize) {
        if (levels == null || levels.isEmpty()) {
            return List.of();
        }
        return levels.stream()
                .limit(TradeGridConstants.MAX_DEPTH_LEVELS)
                .map(d -> new DepthRow(
                        d.price(),
                        d.quantity(),
                        d.quantity() > 0 ? Math.max(1, d.quantity() / lotSize) : 0,
                        d.orders()
                ))
                .toList();
    }
}
