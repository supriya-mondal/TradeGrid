package com.tradegrid.execution.chaser;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ChaserStatus;
import com.tradegrid.execution.ChaserTaskSnapshot;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.persistence.SafeExitRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

public class ChaserTask {

    private final String chaserId;
    private final String runId;
    private final Instrument instrument;
    private final ProductType product;
    private final ChaserProfile profile;
    private final ExitMode exitMode;
    private final int targetQty;
    private final ChaserConfig config;
    private final BrokerAdapter broker;
    private final ChaserPriceCalculator priceCalculator;
    private final BrokerRateLimiter rateLimiter;
    private final Supplier<OrderBookSnapshot> depthSupplier;
    private final SafeExitRepository repository;
    private final AuditService auditService;
    private final Clock clock;

    private volatile ChaserStatus status = ChaserStatus.PLACING;
    private volatile String currentOrderId;
    private volatile BigDecimal currentLimitPrice;
    private volatile int priorFilledQty = 0;
    private volatile int currentOrderFilledQty = 0;
    private volatile int modificationCount = 0;
    private volatile Instant startedAt;
    private volatile Instant lastRepriceAt;
    private volatile boolean aggressiveOverrideRequested = false;
    private volatile boolean needsInitialChaseAlign = false;
    private volatile String message = "Initializing";

    public ChaserTask(
            String chaserId,
            String runId,
            Instrument instrument,
            ProductType product,
            ChaserProfile profile,
            ExitMode exitMode,
            int targetQty,
            ChaserConfig config,
            BrokerAdapter broker,
            ChaserPriceCalculator priceCalculator,
            BrokerRateLimiter rateLimiter,
            Supplier<OrderBookSnapshot> depthSupplier,
            SafeExitRepository repository,
            AuditService auditService,
            Clock clock
    ) {
        this.chaserId = chaserId;
        this.runId = runId;
        this.instrument = instrument;
        this.product = product;
        this.profile = profile;
        this.exitMode = exitMode;
        this.targetQty = targetQty;
        this.config = config;
        this.broker = broker;
        this.priceCalculator = priceCalculator;
        this.rateLimiter = rateLimiter;
        this.depthSupplier = depthSupplier;
        this.repository = repository;
        this.auditService = auditService;
        this.clock = clock;
        this.startedAt = clock.instant();
        this.lastRepriceAt = this.startedAt;
    }

    public boolean isTerminal() {
        return status == ChaserStatus.FILLED
                || status == ChaserStatus.FAILED_STUCK
                || status == ChaserStatus.CANCELLED;
    }

    public void requestAggressiveFill() {
        this.aggressiveOverrideRequested = true;
    }

    public synchronized void cancel(String reason) {
        if (isTerminal()) {
            return;
        }
        String msg = (reason != null && !reason.isBlank()) ? reason : "Cancelled";
        this.status = ChaserStatus.CANCELLED;
        this.message = msg;
        if (currentOrderId != null) {
            try {
                Optional<BrokerOrder> orderOpt = broker.fetchOrder(currentOrderId);
                if (orderOpt.isPresent() && orderOpt.get().status() == OrderStatus.OPEN) {
                    broker.cancelOrder(currentOrderId);
                }
            } catch (RuntimeException ignored) {
            }
        }
        persistOrder(OrderStatus.CANCELLED.name());
        log(AuditSeverity.INFO, "CHASER", instrument.tradingSymbol() + " " + profile + " cancelled: " + msg);
    }

    public synchronized void adoptExistingOrder(String orderId, BigDecimal limitPrice, int filledQty) {
        if (orderId == null || orderId.isBlank()) {
            return;
        }
        this.currentOrderId = orderId;
        this.currentLimitPrice = limitPrice;
        this.currentOrderFilledQty = Math.max(0, filledQty);
        this.startedAt = clock.instant();
        this.lastRepriceAt = this.startedAt;
        this.status = ChaserStatus.CHASING;
        this.needsInitialChaseAlign = true;
        this.message = "Chasing existing order " + orderId + (limitPrice != null ? " @ ₹" + limitPrice : "");
        persistOrder(OrderStatus.OPEN.name());
    }

    public synchronized void notifyManualModify(BigDecimal newPrice) {
        if (isTerminal() || newPrice == null || newPrice.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        this.currentLimitPrice = newPrice;
        this.lastRepriceAt = clock.instant();
        this.message = "Manual price update @ ₹" + newPrice;
        persistOrder(OrderStatus.OPEN.name());
    }

    public synchronized void step() {
        if (isTerminal()) {
            return;
        }
        Instant now = clock.instant();
        OrderBookSnapshot depth = depthSupplier.get();

        if (status == ChaserStatus.PLACING) {
            placeFreshOrder(targetQty, depth, now);
            return;
        }

        Optional<BrokerOrder> orderOpt = broker.fetchOrder(currentOrderId);
        if (orderOpt.isEmpty()) {
            this.status = ChaserStatus.CANCELLED;
            this.message = "Order no longer exists at broker";
            persistOrder(OrderStatus.CANCELLED.name());
            return;
        }
        BrokerOrder order = orderOpt.get();
        if (order.status() == OrderStatus.CANCELLED) {
            this.status = ChaserStatus.CANCELLED;
            this.message = "Order cancelled externally";
            persistOrder(OrderStatus.CANCELLED.name());
            return;
        }
        if (order.price() != null && order.price().compareTo(BigDecimal.ZERO) > 0
                && (currentLimitPrice == null || order.price().compareTo(currentLimitPrice) != 0)) {
            this.currentLimitPrice = order.price();
        }
        this.currentOrderFilledQty = order.filledQty();
        int totalFilled = priorFilledQty + currentOrderFilledQty;

        if (totalFilled >= targetQty || (order.status() == OrderStatus.COMPLETE && totalFilled >= targetQty)) {
            this.status = ChaserStatus.FILLED;
            this.message = "Filled " + targetQty + " @ ₹" + currentLimitPrice;
            persistOrder(OrderStatus.COMPLETE.name());
            log(AuditSeverity.INFO, "CHASER",
                    instrument.tradingSymbol() + " " + profile + " FILLED " + targetQty + " qty @ ₹" + currentLimitPrice);
            return;
        }

        if (order.status() == OrderStatus.REJECTED) {
            this.status = ChaserStatus.FAILED_STUCK;
            this.message = "Order rejected: " + order.statusMessage();
            persistOrder(OrderStatus.REJECTED.name());
            log(AuditSeverity.ERROR, "CHASER", instrument.tradingSymbol() + " rejected: " + order.statusMessage());
            return;
        }

        // Cancel-and-Replace Guard at maxModsBeforeReplace (default 20)
        if (modificationCount >= config.maxModsBeforeReplace()) {
            performCancelAndReplace(depth, now);
            return;
        }

        if (needsInitialChaseAlign) {
            this.needsInitialChaseAlign = false;
            BigDecimal initialTarget = profile.isBuySide()
                    ? priceCalculator.computeShortInitialPrice(depth, config, instrument.upperCircuit())
                    : priceCalculator.computeLongInitialPrice(depth, config);
            if (initialTarget != null && (currentLimitPrice == null || initialTarget.compareTo(currentLimitPrice) != 0)) {
                modifyWorkingOrder(initialTarget, totalFilled, now);
                if (status != ChaserStatus.FAILED_STUCK) {
                    this.message = "Modified existing order to ₹" + initialTarget;
                }
            }
            return;
        }

        if (profile.isBuySide()) {
            stepShortChaser(depth, now, totalFilled);
        } else {
            stepLongChaser(depth, now, totalFilled);
        }
    }

    private void stepShortChaser(OrderBookSnapshot depth, Instant now, int totalFilled) {
        if (aggressiveOverrideRequested) {
            this.aggressiveOverrideRequested = false;
            BigDecimal bestAsk = priceCalculator.extractBestAsk(depth);
            BigDecimal capPrice = priceCalculator.computeShortSafetyCap(
                    bestAsk != null ? bestAsk : currentLimitPrice,
                    config,
                    instrument.upperCircuit()
            );
            modifyWorkingOrder(capPrice, totalFilled, now);
            this.status = ChaserStatus.ESCALATED_SAFETY_CAP;
            this.message = "Aggressive Safety Cap override @ ₹" + capPrice;
            log(AuditSeverity.WARN, "CHASER", instrument.tradingSymbol() + " aggressive Safety Cap override @ ₹" + capPrice);
            return;
        }

        long elapsedMs = Duration.between(startedAt, now).toMillis();
        long sinceRepriceMs = Duration.between(lastRepriceAt, now).toMillis();

        if (elapsedMs >= config.shortEscalationMs()) {
            if (status != ChaserStatus.ESCALATED_SAFETY_CAP) {
                BigDecimal bestAsk = priceCalculator.extractBestAsk(depth);
                BigDecimal capPrice = priceCalculator.computeShortSafetyCap(
                        bestAsk != null ? bestAsk : currentLimitPrice,
                        config,
                        instrument.upperCircuit()
                );
                modifyWorkingOrder(capPrice, totalFilled, now);
                this.status = ChaserStatus.ESCALATED_SAFETY_CAP;
                this.message = "Escalated to Short Safety Cap ₹" + capPrice;
                log(AuditSeverity.WARN, "CHASER", instrument.tradingSymbol() + " escalated to Safety Cap ₹" + capPrice);
            } else if (elapsedMs >= config.shortEscalationMs() * 2) {
                this.status = ChaserStatus.FAILED_STUCK;
                this.message = "Short stuck past Safety Cap timeout";
                log(AuditSeverity.CRITICAL, "CHASER", instrument.tradingSymbol() + " FAILED_STUCK past Safety Cap");
            }
            return;
        }

        if (sinceRepriceMs >= config.shortRepriceMs()) {
            BigDecimal nextPrice = priceCalculator.computeShortInitialPrice(depth, config, instrument.upperCircuit());
            if (nextPrice.compareTo(currentLimitPrice) != 0) {
                modifyWorkingOrder(nextPrice, totalFilled, now);
                this.message = "Short repriced to ₹" + nextPrice;
            } else {
                this.lastRepriceAt = now;
            }
        }
    }

    private void stepLongChaser(OrderBookSnapshot depth, Instant now, int totalFilled) {
        if (aggressiveOverrideRequested) {
            this.aggressiveOverrideRequested = false;
            BigDecimal aggressivePrice = priceCalculator.computeLongAggressivePrice(depth, config);
            modifyWorkingOrder(aggressivePrice, totalFilled, now);
            this.message = "Aggressive fill override @ ₹" + aggressivePrice;
            log(AuditSeverity.INFO, "CHASER", instrument.tradingSymbol() + " aggressive override @ ₹" + aggressivePrice);
            return;
        }

        long sinceRepriceMs = Duration.between(lastRepriceAt, now).toMillis();
        if (sinceRepriceMs >= config.longStepIntervalMs()) {
            BigDecimal nextPrice = priceCalculator.computeLongNextStepPrice(currentLimitPrice, config);
            if (nextPrice.compareTo(currentLimitPrice) != 0) {
                modifyWorkingOrder(nextPrice, totalFilled, now);
                this.message = "Long stepped 1 tick to ₹" + nextPrice;
            } else {
                this.lastRepriceAt = now;
            }
        }
    }

    private void performCancelAndReplace(OrderBookSnapshot depth, Instant now) {
        this.status = ChaserStatus.CANCEL_REPLACING;
        this.message = "Cancel-and-Replace triggered at " + modificationCount + " mods";
        rateLimiter.acquire();
        try {
            broker.cancelOrder(currentOrderId);
        } catch (RuntimeException e) {
            this.status = ChaserStatus.FAILED_STUCK;
            this.message = "Broker order error: " + e.getMessage();
            persistOrder(OrderStatus.REJECTED.name());
            log(AuditSeverity.ERROR, "CHASER", instrument.tradingSymbol() + " cancel error: " + e.getMessage());
            return;
        }

        // Bounded poll until terminal cancel confirmation before reconciling fills
        Optional<BrokerOrder> terminalOpt = Optional.empty();
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline) {
            terminalOpt = broker.fetchOrder(currentOrderId);
            if (terminalOpt.isEmpty() || terminalOpt.get().status() != OrderStatus.OPEN) {
                break;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (terminalOpt.isEmpty()) {
            terminalOpt = broker.fetchOrder(currentOrderId);
        }

        int filledInChain = terminalOpt.map(BrokerOrder::filledQty).orElse(currentOrderFilledQty);
        this.priorFilledQty += filledInChain;
        this.currentOrderFilledQty = 0;

        persistOrder(terminalOpt.map(o -> o.status().name()).orElse(OrderStatus.CANCELLED.name()));

        int remainingQty = targetQty - priorFilledQty;
        if (remainingQty <= 0) {
            this.status = ChaserStatus.FILLED;
            this.message = "Filled during cancel-and-replace (" + targetQty + " qty)";
            return;
        }

        log(AuditSeverity.INFO, "CHASER",
                instrument.tradingSymbol() + " Cancel-and-Replace at " + modificationCount
                        + " mods; placing fresh order for remaining " + remainingQty + " qty");
        this.modificationCount = 0;
        placeFreshOrder(remainingQty, depth, now);
    }

    private void placeFreshOrder(int qty, OrderBookSnapshot depth, Instant now) {
        OrderSide side = profile.isBuySide() ? OrderSide.BUY : OrderSide.SELL;
        BigDecimal initialPrice;
        ChaserStatus nextStatus = ChaserStatus.CHASING;

        if (profile.isBuySide()) {
            if (exitMode == ExitMode.EMERGENCY) {
                BigDecimal bestAsk = priceCalculator.extractBestAsk(depth);
                initialPrice = priceCalculator.computeShortSafetyCap(
                        bestAsk != null ? bestAsk : new BigDecimal("100.00"),
                        config,
                        instrument.upperCircuit()
                );
                nextStatus = ChaserStatus.ESCALATED_SAFETY_CAP;
            } else {
                initialPrice = priceCalculator.computeShortInitialPrice(depth, config, instrument.upperCircuit());
            }
        } else {
            initialPrice = priceCalculator.computeLongInitialPrice(depth, config);
        }

        rateLimiter.acquire();
        String orderId;
        try {
            orderId = broker.placeOrder(new OrderRequest(
                    instrument.tradingSymbol(),
                    instrument.exchange(),
                    product,
                    side,
                    OrderType.LIMIT,
                    initialPrice,
                    qty,
                    chaserId
            ));
        } catch (RuntimeException e) {
            this.status = ChaserStatus.FAILED_STUCK;
            this.message = "Broker order error: " + e.getMessage();
            persistOrder(OrderStatus.REJECTED.name());
            log(AuditSeverity.ERROR, "CHASER", instrument.tradingSymbol() + " place order error: " + e.getMessage());
            return;
        }

        this.currentOrderId = orderId;
        this.currentLimitPrice = initialPrice;
        this.lastRepriceAt = now;
        this.status = nextStatus;
        this.message = "Placed " + side + " LIMIT " + qty + " @ ₹" + initialPrice;
        persistOrder(OrderStatus.OPEN.name());
        log(AuditSeverity.INFO, "CHASER", instrument.tradingSymbol() + " placed " + side + " " + qty + " @ ₹" + initialPrice);
    }

    private void modifyWorkingOrder(BigDecimal newPrice, int totalFilled, Instant now) {
        int remainingInCurrentOrder = Math.max(1, targetQty - priorFilledQty);
        rateLimiter.acquire();
        try {
            broker.modifyOrder(currentOrderId, newPrice, remainingInCurrentOrder);
        } catch (RuntimeException e) {
            this.status = ChaserStatus.FAILED_STUCK;
            this.message = "Broker order error: " + e.getMessage();
            persistOrder(OrderStatus.REJECTED.name());
            log(AuditSeverity.ERROR, "CHASER", instrument.tradingSymbol() + " modify order error: " + e.getMessage());
            return;
        }
        this.currentLimitPrice = newPrice;
        this.modificationCount++;
        this.lastRepriceAt = now;
        persistOrder(OrderStatus.OPEN.name());
    }

    private void persistOrder(String orderStatus) {
        if (repository == null || currentOrderId == null) {
            return;
        }
        OrderSide side = profile.isBuySide() ? OrderSide.BUY : OrderSide.SELL;
        repository.upsertExecutionOrder(new SafeExitRepository.ExecutionOrderRow(
                currentOrderId,
                runId,
                chaserId,
                instrument.tradingSymbol(),
                side.name(),
                targetQty,
                priorFilledQty + currentOrderFilledQty,
                currentLimitPrice != null ? currentLimitPrice : BigDecimal.ZERO,
                modificationCount,
                orderStatus
        ));
    }

    private void log(AuditSeverity severity, String category, String msg) {
        if (auditService != null) {
            auditService.log(severity, category, msg);
        }
    }

    public ChaserTaskSnapshot snapshot() {
        return new ChaserTaskSnapshot(
                chaserId,
                runId,
                instrument.tradingSymbol(),
                profile,
                targetQty,
                priorFilledQty + currentOrderFilledQty,
                currentLimitPrice,
                modificationCount,
                config.maxModsBeforeReplace(),
                status,
                currentOrderId,
                message,
                clock.instant()
        );
    }

    public ChaserStatus getStatus() {
        return status;
    }

    public int getModificationCount() {
        return modificationCount;
    }

    public BigDecimal getCurrentLimitPrice() {
        return currentLimitPrice;
    }

    public String getCurrentOrderId() {
        return currentOrderId;
    }

    public String getRunId() {
        return runId;
    }
}
