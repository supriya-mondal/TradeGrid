package com.tradegrid.execution.exit;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ChaserStatus;
import com.tradegrid.execution.ChaserTaskSnapshot;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.ExitSequenceMode;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.SafeExitState;
import com.tradegrid.execution.chaser.ChaserTask;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.SafeExitRepository;
import com.tradegrid.risk.hedge.PositionExclusionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
public class SafeExitOrchestrator {

    private final BrokerRouter brokerRouter;
    private final ScopeFilter scopeFilter;
    private final RealMtmEngine realMtmEngine;
    private final SmartLimitChaserService chaserService;
    private final SafeExitRepository repository;
    private final AuditService auditService;
    private final Clock clock;
    private final PositionExclusionService exclusionService;

    private final List<Consumer<SafeExitRunSnapshot>> listeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> clearListeners = new CopyOnWriteArrayList<>();
    private final AtomicReference<SafeExitRunSnapshot> latestRun = new AtomicReference<>();
    private volatile String abortedRunId;
    private volatile Thread activeRunThread;

    public SafeExitOrchestrator(
            BrokerRouter brokerRouter,
            ScopeFilter scopeFilter,
            RealMtmEngine realMtmEngine,
            SmartLimitChaserService chaserService,
            SafeExitRepository repository,
            AuditService auditService,
            Clock clock
    ) {
        this(brokerRouter, scopeFilter, realMtmEngine, chaserService, repository, auditService, clock, null);
    }

    @Autowired
    public SafeExitOrchestrator(
            BrokerRouter brokerRouter,
            ScopeFilter scopeFilter,
            RealMtmEngine realMtmEngine,
            SmartLimitChaserService chaserService,
            SafeExitRepository repository,
            AuditService auditService,
            Clock clock,
            PositionExclusionService exclusionService
    ) {
        this.brokerRouter = brokerRouter;
        this.scopeFilter = scopeFilter;
        this.realMtmEngine = realMtmEngine;
        this.chaserService = chaserService;
        this.repository = repository;
        this.auditService = auditService;
        this.clock = clock;
        this.exclusionService = exclusionService;
    }

    public void addListener(Consumer<SafeExitRunSnapshot> listener) {
        listeners.add(listener);
    }

    public void addClearListener(Runnable listener) {
        clearListeners.add(listener);
    }

    public SafeExitRunSnapshot getLatestRun() {
        return latestRun.get();
    }

    public synchronized boolean dismissLatestRun(String runId) {
        SafeExitRunSnapshot current = latestRun.get();
        if (current == null || isRunningState(current.state())) {
            return false;
        }
        if (runId != null && !runId.isBlank() && !runId.equals(current.runId())) {
            return false;
        }
        latestRun.set(null);
        for (Runnable listener : clearListeners) {
            listener.run();
        }
        return true;
    }

    public synchronized SafeExitRunSnapshot abortActiveRun(String reason) {
        SafeExitRunSnapshot current = latestRun.get();
        if (current == null || !isRunningState(current.state())) {
            return current;
        }
        this.abortedRunId = current.runId();
        String msg = (reason != null && !reason.isBlank()) ? reason : "Safe Exit cancelled by trader";
        chaserService.cancelAllForRun(current.runId(), msg);
        Thread thread = this.activeRunThread;
        if (thread != null) {
            thread.interrupt();
        }
        realMtmEngine.refreshPositions();
        return finishRun(current, SafeExitState.CANCELLED, List.of(), msg);
    }

    public synchronized void abortAndDismissIfRunning(String reason) {
        SafeExitRunSnapshot current = latestRun.get();
        if (current != null && isRunningState(current.state())) {
            abortActiveRun(reason);
        }
        dismissLatestRun(null);
    }

    private boolean isAborted(String runId) {
        return runId != null && runId.equals(abortedRunId);
    }

    public synchronized SafeExitRunSnapshot triggerSafeExit(
            ExitMode requestedMode,
            ExitSequenceMode requestedSequenceMode,
            Integer requestedBatchLots
    ) {
        SafeExitRunSnapshot current = latestRun.get();
        if (current != null && isRunningState(current.state())) {
            return current;
        }

        ChaserConfig config = chaserService.getConfig();
        ExitMode exitMode = requestedMode != null ? requestedMode : ExitMode.GRACEFUL;
        ExitSequenceMode seqMode = requestedSequenceMode != null
                ? requestedSequenceMode
                : config.defaultSequenceMode();
        int batchLots = (requestedBatchLots != null && requestedBatchLots > 0)
                ? requestedBatchLots
                : config.defaultBatchLots();

        MtmSnapshot mtmBefore = realMtmEngine.evaluateSnapshot();
        String runId = "EXIT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        SafeExitRunSnapshot initial = new SafeExitRunSnapshot(
                runId,
                exitMode,
                seqMode,
                batchLots,
                SafeExitState.CANCELLING_OPEN_ORDERS,
                mtmBefore.totalRealMtm(),
                0,
                0,
                0,
                0,
                List.of(),
                List.of(),
                "Initiating Safe Exit (" + exitMode + ", " + seqMode + ")",
                clock.instant(),
                null
        );
        this.abortedRunId = null;
        publish(initial);

        this.activeRunThread = Thread.ofVirtual().name("safe-exit-" + runId).start(() -> executeRun(initial));
        return initial;
    }

    public synchronized SafeExitRunSnapshot triggerSinglePositionExit(
            String tradingSymbol,
            ExitMode requestedMode
    ) {
        if (tradingSymbol == null || tradingSymbol.isBlank()) {
            throw new IllegalArgumentException("tradingSymbol is required");
        }
        SafeExitRunSnapshot current = latestRun.get();
        if (current != null && isRunningState(current.state())) {
            return current;
        }

        ChaserConfig config = chaserService.getConfig();
        ExitMode exitMode = requestedMode != null ? requestedMode : ExitMode.GRACEFUL;
        MtmSnapshot mtmBefore = realMtmEngine.evaluateSnapshot();
        String runId = "EXIT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        SafeExitRunSnapshot initial = new SafeExitRunSnapshot(
                runId,
                exitMode,
                ExitSequenceMode.ALL_SHORTS_THEN_ALL_LONGS,
                config.defaultBatchLots(),
                SafeExitState.CANCELLING_OPEN_ORDERS,
                mtmBefore.totalRealMtm(),
                0,
                0,
                0,
                0,
                List.of(),
                List.of(),
                "Initiating Single-Leg Exit for " + tradingSymbol + " (" + exitMode + ")",
                clock.instant(),
                null
        );
        this.abortedRunId = null;
        publish(initial);

        this.activeRunThread = Thread.ofVirtual().name("safe-exit-" + runId)
                .start(() -> executeSinglePositionRun(initial, tradingSymbol.trim()));
        return initial;
    }

    public SafeExitRunSnapshot executeSinglePositionRun(SafeExitRunSnapshot initial, String tradingSymbol) {
        BrokerAdapter broker = brokerRouter.activeAdapter();
        SafeExitRunSnapshot state = initial;

        auditService.log(
                AuditSeverity.WARN,
                "SAFE_EXIT",
                "Single-leg Safe Exit " + state.runId() + " started for " + tradingSymbol
                        + " (" + state.exitMode() + "), Decision Real MTM: ₹" + state.decisionRealMtm()
        );

        state = updateState(state, SafeExitState.CANCELLING_OPEN_ORDERS,
                "Cancelling open working orders for " + tradingSymbol + "...");
        cancelOpenWorkingOrdersForSymbol(broker, tradingSymbol);

        state = updateState(state, SafeExitState.RECONCILING_POSITIONS,
                "Reconciling net broker position for " + tradingSymbol + "...");
        BrokerPosition target = broker.fetchOpenPositions().stream()
                .filter(scopeFilter::isManagedPosition)
                .filter(p -> tradingSymbol.equalsIgnoreCase(p.tradingSymbol()) && p.netQty() != 0)
                .findFirst()
                .orElse(null);

        if (target == null) {
            realMtmEngine.refreshPositions();
            return finishRun(state, SafeExitState.COMPLETED, List.of(),
                    "Position " + tradingSymbol + " is already flat.");
        }

        boolean isShort = target.netQty() < 0;
        state = new SafeExitRunSnapshot(
                state.runId(),
                state.exitMode(),
                state.sequenceMode(),
                state.batchLots(),
                isShort ? SafeExitState.CLOSING_SHORTS : SafeExitState.CLOSING_LONGS,
                state.decisionRealMtm(),
                isShort ? 1 : 0,
                0,
                isShort ? 0 : 1,
                0,
                List.of(),
                List.of(),
                "Closing " + (isShort ? "Short" : "Long") + " leg " + target.tradingSymbol() + "...",
                state.startedAt(),
                null
        );
        publish(state);

        int remaining = Math.abs(target.netQty());
        int maxOrderQty = TradeGridConstants.maxOrderQty(
                target.instrument().lotSize(),
                target.instrument().freezeQty()
        );
        ChaserProfile profile = isShort ? ChaserProfile.SHORT_EXIT : ChaserProfile.LONG_EXIT;
        while (remaining > 0) {
            if (isAborted(state.runId())) {
                return latestRun.get();
            }
            int sliceQty = Math.min(remaining, maxOrderQty);
            ChaserTask task = chaserService.createTask(
                    state.runId(),
                    target.instrument(),
                    ProductType.valueOf(target.product()),
                    profile,
                    state.exitMode(),
                    sliceQty,
                    broker
            );
            SafeExitRunSnapshot currentRef = state;
            ChaserTaskSnapshot res = chaserService.runToCompletion(task, () -> publish(withChasers(currentRef)));
            if (isAborted(state.runId())) {
                return latestRun.get();
            }
            if (isShort && res.status() != ChaserStatus.FILLED) {
                return haltStuckShorts(state, List.of(target.tradingSymbol()));
            }
            remaining -= sliceQty;
        }

        state = withCounts(state, isShort ? 1 : 0, isShort ? 0 : 1);
        realMtmEngine.refreshPositions();
        return finishRun(state, SafeExitState.COMPLETED, List.of(),
                "Single-leg Safe Exit completed for " + target.tradingSymbol() + ".");
    }

    public SafeExitRunSnapshot executeRun(SafeExitRunSnapshot initial) {
        String runId = initial.runId();
        BrokerAdapter broker = brokerRouter.activeAdapter();
        SafeExitRunSnapshot state = initial;

        auditService.log(
                AuditSeverity.WARN,
                "SAFE_EXIT",
                "Safe Exit " + runId + " started (" + state.exitMode() + " / " + state.sequenceMode()
                        + "), Decision Real MTM: ₹" + state.decisionRealMtm()
        );

        // Step 1: Cancel all open working orders on eligible instruments
        state = updateState(state, SafeExitState.CANCELLING_OPEN_ORDERS, "Cancelling open working orders...");
        List<BrokerPosition> preCancelPositions = broker.fetchOpenPositions().stream()
                .filter(scopeFilter::isManagedPosition)
                .filter(p -> p.netQty() != 0)
                .toList();
        Set<String> preCancelSkipped = exclusionService != null
                ? exclusionService.computeSkippedSymbolsForExit(preCancelPositions)
                : Set.of();
        cancelOpenWorkingOrders(broker, preCancelSkipped);

        // Step 2: Re-reconcile exact remaining net positions (Anti-Flip Invariant)
        state = updateState(state, SafeExitState.RECONCILING_POSITIONS, "Reconciling net broker positions...");
        List<BrokerPosition> managedPositions = broker.fetchOpenPositions().stream()
                .filter(scopeFilter::isManagedPosition)
                .filter(p -> p.netQty() != 0)
                .toList();

        Set<String> skippedSymbols = exclusionService != null
                ? exclusionService.computeSkippedSymbolsForExit(managedPositions)
                : Set.of();
        if (!skippedSymbols.isEmpty()) {
            auditService.log(
                    AuditSeverity.INFO,
                    "SAFE_EXIT",
                    "Skipping excluded / hedge-protected position(s): " + skippedSymbols
            );
        }

        List<BrokerPosition> openPositions = managedPositions.stream()
                .filter(p -> !skippedSymbols.contains(p.tradingSymbol()))
                .toList();

        if (openPositions.isEmpty()) {
            SafeExitRunSnapshot done = finishRun(state, SafeExitState.COMPLETED, List.of(),
                    "No open positions remaining after reconciliation; account is flat.");
            return done;
        }

        Map<String, BrokerPosition> shorts = new LinkedHashMap<>();
        Map<String, BrokerPosition> longs = new LinkedHashMap<>();
        for (BrokerPosition p : openPositions) {
            if (p.netQty() < 0) {
                shorts.put(p.tradingSymbol(), p);
            } else {
                longs.put(p.tradingSymbol(), p);
            }
        }

        state = new SafeExitRunSnapshot(
                state.runId(),
                state.exitMode(),
                state.sequenceMode(),
                state.batchLots(),
                state.state(),
                state.decisionRealMtm(),
                shorts.size(),
                0,
                longs.size(),
                0,
                List.of(),
                List.of(),
                "Reconciled " + shorts.size() + " Short leg(s) and " + longs.size() + " Long leg(s)",
                state.startedAt(),
                null
        );
        publish(state);

        if (isAborted(runId)) {
            return latestRun.get();
        }
        if (state.sequenceMode() == ExitSequenceMode.INTERLEAVED_BATCHES) {
            return executeInterleavedBatches(state, broker, shorts, longs);
        }
        return executeAllShortsThenAllLongs(state, broker, shorts, longs);
    }

    private SafeExitRunSnapshot executeAllShortsThenAllLongs(
            SafeExitRunSnapshot state,
            BrokerAdapter broker,
            Map<String, BrokerPosition> shorts,
            Map<String, BrokerPosition> longs
    ) {
        AtomicInteger shortsDone = new AtomicInteger(0);
        if (!shorts.isEmpty()) {
            state = updateState(state, SafeExitState.CLOSING_SHORTS,
                    "Closing " + shorts.size() + " Short position(s) via Smart Limit Chaser...");
            AtomicReference<SafeExitRunSnapshot> stateRef = new AtomicReference<>(state);
            List<String> stuckSymbols = Collections.synchronizedList(new ArrayList<>());

            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (BrokerPosition shortPos : shorts.values()) {
                    CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                        int remaining = Math.abs(shortPos.netQty());
                        int maxOrderQty = TradeGridConstants.maxOrderQty(
                                shortPos.instrument().lotSize(),
                                shortPos.instrument().freezeQty()
                        );
                        while (remaining > 0) {
                            if (isAborted(stateRef.get().runId())) {
                                return;
                            }
                            int sliceQty = Math.min(remaining, maxOrderQty);
                            ChaserTask task = chaserService.createTask(
                                    stateRef.get().runId(),
                                    shortPos.instrument(),
                                    ProductType.valueOf(shortPos.product()),
                                    ChaserProfile.SHORT_EXIT,
                                    stateRef.get().exitMode(),
                                    sliceQty,
                                    broker
                            );
                            ChaserTaskSnapshot result = chaserService.runToCompletion(task, () -> {
                                synchronized (stateRef) {
                                    publish(withChasers(stateRef.get()));
                                }
                            });
                            if (isAborted(stateRef.get().runId())) {
                                return;
                            }
                            if (result.status() != ChaserStatus.FILLED) {
                                stuckSymbols.add(shortPos.tradingSymbol());
                                return;
                            }
                            remaining -= sliceQty;
                        }
                        int done = shortsDone.incrementAndGet();
                        synchronized (stateRef) {
                            SafeExitRunSnapshot updated = withCounts(stateRef.get(), done, 0);
                            stateRef.set(updated);
                            publish(updated);
                        }
                    }, executor);
                    futures.add(future);
                }
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            }

            state = stateRef.get();
            if (isAborted(state.runId())) {
                return latestRun.get();
            }
            if (!stuckSymbols.isEmpty()) {
                return haltStuckShorts(state, List.of(stuckSymbols.toArray(String[]::new)));
            }
            realMtmEngine.refreshPositions();
        }

        int longsDone = 0;
        if (!longs.isEmpty()) {
            state = updateState(state, SafeExitState.CLOSING_LONGS,
                    "All Shorts flat. Closing " + longs.size() + " Long position(s)...");
            for (BrokerPosition longPos : longs.values()) {
                int remaining = Math.abs(longPos.netQty());
                int maxOrderQty = TradeGridConstants.maxOrderQty(
                        longPos.instrument().lotSize(),
                        longPos.instrument().freezeQty()
                );
                while (remaining > 0) {
                    if (isAborted(state.runId())) {
                        return latestRun.get();
                    }
                    int sliceQty = Math.min(remaining, maxOrderQty);
                    ChaserTask task = chaserService.createTask(
                            state.runId(),
                            longPos.instrument(),
                            ProductType.valueOf(longPos.product()),
                            ChaserProfile.LONG_EXIT,
                            state.exitMode(),
                            sliceQty,
                            broker
                    );
                    SafeExitRunSnapshot currentRef = state;
                    chaserService.runToCompletion(task, () -> publish(withChasers(currentRef)));
                    if (isAborted(state.runId())) {
                        return latestRun.get();
                    }
                    remaining -= sliceQty;
                }
                longsDone++;
                state = withCounts(state, shortsDone.get(), longsDone);
                publish(state);
            }
        }

        realMtmEngine.refreshPositions();
        return finishRun(state, SafeExitState.COMPLETED, List.of(),
                "Safe Exit completed: closed " + shortsDone.get() + " Short and " + longsDone + " Long leg(s).");
    }

    private SafeExitRunSnapshot executeInterleavedBatches(
            SafeExitRunSnapshot state,
            BrokerAdapter broker,
            Map<String, BrokerPosition> shorts,
            Map<String, BrokerPosition> longs
    ) {
        Map<String, Integer> shortRemaining = new LinkedHashMap<>();
        shorts.forEach((sym, pos) -> shortRemaining.put(sym, Math.abs(pos.netQty())));
        Map<String, Integer> longRemaining = new LinkedHashMap<>();
        longs.forEach((sym, pos) -> longRemaining.put(sym, Math.abs(pos.netQty())));

        int batchLots = Math.max(1, state.batchLots());
        while (hasRemaining(shortRemaining) || hasRemaining(longRemaining)) {
            if (isAborted(state.runId())) {
                return latestRun.get();
            }
            if (hasRemaining(shortRemaining)) {
                state = updateState(state, SafeExitState.CLOSING_SHORTS,
                        "Interleaved Batch: closing up to " + batchLots + " lot(s) per Short...");
                for (Map.Entry<String, Integer> entry : shortRemaining.entrySet()) {
                    if (isAborted(state.runId())) {
                        return latestRun.get();
                    }
                    int rem = entry.getValue();
                    if (rem <= 0) continue;
                    BrokerPosition pos = shorts.get(entry.getKey());
                    int maxOrderQty = TradeGridConstants.maxOrderQty(pos.instrument().lotSize(), pos.instrument().freezeQty());
                    int batchQty = Math.min(rem, Math.min(maxOrderQty, batchLots * pos.instrument().lotSize()));
                    ChaserTask task = chaserService.createTask(
                            state.runId(), pos.instrument(), ProductType.valueOf(pos.product()),
                            ChaserProfile.SHORT_EXIT, state.exitMode(), batchQty, broker
                    );
                    SafeExitRunSnapshot currentRef = state;
                    ChaserTaskSnapshot res = chaserService.runToCompletion(task, () -> publish(withChasers(currentRef)));
                    if (isAborted(state.runId())) {
                        return latestRun.get();
                    }
                    if (res.status() != ChaserStatus.FILLED) {
                        return haltStuckShorts(state, List.of(pos.tradingSymbol()));
                    }
                    entry.setValue(rem - batchQty);
                }
            }

            if (hasRemaining(longRemaining)) {
                if (isAborted(state.runId())) {
                    return latestRun.get();
                }
                state = updateState(state, SafeExitState.CLOSING_LONGS,
                        "Interleaved Batch: closing up to " + batchLots + " lot(s) per Long...");
                for (Map.Entry<String, Integer> entry : longRemaining.entrySet()) {
                    if (isAborted(state.runId())) {
                        return latestRun.get();
                    }
                    int rem = entry.getValue();
                    if (rem <= 0) continue;
                    BrokerPosition pos = longs.get(entry.getKey());
                    int maxOrderQty = TradeGridConstants.maxOrderQty(pos.instrument().lotSize(), pos.instrument().freezeQty());
                    int batchQty = Math.min(rem, Math.min(maxOrderQty, batchLots * pos.instrument().lotSize()));
                    ChaserTask task = chaserService.createTask(
                            state.runId(), pos.instrument(), ProductType.valueOf(pos.product()),
                            ChaserProfile.LONG_EXIT, state.exitMode(), batchQty, broker
                    );
                    SafeExitRunSnapshot currentRef = state;
                    chaserService.runToCompletion(task, () -> publish(withChasers(currentRef)));
                    if (isAborted(state.runId())) {
                        return latestRun.get();
                    }
                    entry.setValue(rem - batchQty);
                }
            }

            int shortsDone = (int) shortRemaining.values().stream().filter(v -> v <= 0).count();
            int longsDone = (int) longRemaining.values().stream().filter(v -> v <= 0).count();
            state = withCounts(state, shortsDone, longsDone);
            publish(state);
        }

        realMtmEngine.refreshPositions();
        return finishRun(state, SafeExitState.COMPLETED, List.of(),
                "Interleaved Safe Exit completed across " + shorts.size() + " Short and " + longs.size() + " Long leg(s).");
    }

    private SafeExitRunSnapshot haltStuckShorts(SafeExitRunSnapshot state, List<String> stuckSymbols) {
        realMtmEngine.refreshPositions();
        String joined = String.join(", ", stuckSymbols);
        auditService.log(
                AuditSeverity.CRITICAL,
                "ZERO_NAKED_SHORT_HALT",
                "CRITICAL: Short leg(s) [" + joined + "] failed to fill! Halting ALL Long exits to preserve hedge margin."
        );
        return finishRun(state, SafeExitState.HALTED_STUCK_SHORT, stuckSymbols,
                "HALTED: Short(s) [" + joined + "] stuck/rejected. Long hedges remain safely open.");
    }

    private void cancelOpenWorkingOrders(BrokerAdapter broker, Set<String> skippedSymbols) {
        List<BrokerOrder> openOrders = broker.fetchOpenOrders();
        if (openOrders.isEmpty()) {
            return;
        }
        Set<String> eligibleSymbols = broker.fetchOpenPositions().stream()
                .filter(scopeFilter::isManagedPosition)
                .map(BrokerPosition::tradingSymbol)
                .filter(sym -> !skippedSymbols.contains(sym))
                .collect(Collectors.toSet());

        List<String> cancelledIds = new ArrayList<>();
        for (BrokerOrder order : openOrders) {
            if (skippedSymbols.contains(order.tradingSymbol())) {
                continue;
            }
            if (eligibleSymbols.isEmpty() || eligibleSymbols.contains(order.tradingSymbol())) {
                broker.cancelOrder(order.orderId());
                cancelledIds.add(order.orderId());
                auditService.log(AuditSeverity.INFO, "SAFE_EXIT",
                        "Cancelled working order " + order.orderId() + " (" + order.tradingSymbol() + ")");
            }
        }

        // Bounded poll for terminal cancel confirmation
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline && !cancelledIds.isEmpty()) {
            boolean allTerminal = cancelledIds.stream().allMatch(id ->
                    broker.fetchOrder(id)
                            .map(o -> o.status() != OrderStatus.OPEN)
                            .orElse(true)
            );
            if (allTerminal) {
                break;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void cancelOpenWorkingOrdersForSymbol(BrokerAdapter broker, String tradingSymbol) {
        List<BrokerOrder> openOrders = broker.fetchOpenOrders();
        if (openOrders.isEmpty()) {
            return;
        }
        List<String> cancelledIds = new ArrayList<>();
        for (BrokerOrder order : openOrders) {
            if (tradingSymbol.equalsIgnoreCase(order.tradingSymbol())) {
                broker.cancelOrder(order.orderId());
                cancelledIds.add(order.orderId());
                auditService.log(AuditSeverity.INFO, "SAFE_EXIT",
                        "Cancelled working order " + order.orderId() + " (" + order.tradingSymbol() + ")");
            }
        }
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline && !cancelledIds.isEmpty()) {
            boolean allTerminal = cancelledIds.stream().allMatch(id ->
                    broker.fetchOrder(id)
                            .map(o -> o.status() != OrderStatus.OPEN)
                            .orElse(true)
            );
            if (allTerminal) {
                break;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static boolean hasRemaining(Map<String, Integer> map) {
        return map.values().stream().anyMatch(v -> v > 0);
    }

    private SafeExitRunSnapshot updateState(SafeExitRunSnapshot base, SafeExitState newState, String summary) {
        SafeExitRunSnapshot updated = new SafeExitRunSnapshot(
                base.runId(),
                base.exitMode(),
                base.sequenceMode(),
                base.batchLots(),
                newState,
                base.decisionRealMtm(),
                base.shortsTotal(),
                base.shortsCompleted(),
                base.longsTotal(),
                base.longsCompleted(),
                base.stuckShorts(),
                chaserService.snapshotsForRun(base.runId()),
                summary,
                base.startedAt(),
                null
        );
        publish(updated);
        return updated;
    }

    private SafeExitRunSnapshot withCounts(SafeExitRunSnapshot base, int shortsDone, int longsDone) {
        return new SafeExitRunSnapshot(
                base.runId(),
                base.exitMode(),
                base.sequenceMode(),
                base.batchLots(),
                base.state(),
                base.decisionRealMtm(),
                base.shortsTotal(),
                shortsDone,
                base.longsTotal(),
                longsDone,
                base.stuckShorts(),
                chaserService.snapshotsForRun(base.runId()),
                base.summary(),
                base.startedAt(),
                base.completedAt()
        );
    }

    private SafeExitRunSnapshot withChasers(SafeExitRunSnapshot base) {
        return new SafeExitRunSnapshot(
                base.runId(),
                base.exitMode(),
                base.sequenceMode(),
                base.batchLots(),
                base.state(),
                base.decisionRealMtm(),
                base.shortsTotal(),
                base.shortsCompleted(),
                base.longsTotal(),
                base.longsCompleted(),
                base.stuckShorts(),
                chaserService.snapshotsForRun(base.runId()),
                base.summary(),
                base.startedAt(),
                base.completedAt()
        );
    }

    private SafeExitRunSnapshot finishRun(
            SafeExitRunSnapshot base,
            SafeExitState finalState,
            List<String> stuckShorts,
            String summary
    ) {
        String finalSummary = summary;
        if (finalState == SafeExitState.COMPLETED) {
            MtmSnapshot after = realMtmEngine.evaluateSnapshot();
            BigDecimal decisionMtm = base.decisionRealMtm() != null ? base.decisionRealMtm() : BigDecimal.ZERO;
            BigDecimal postMtm = after.totalRealMtm() != null ? after.totalRealMtm() : BigDecimal.ZERO;
            BigDecimal slippage = postMtm.subtract(decisionMtm).setScale(2, RoundingMode.HALF_UP);
            finalSummary = summary + " | Decision Real MTM: ₹" + decisionMtm
                    + ", Post-Exit MTM: ₹" + postMtm
                    + ", Slippage: ₹" + slippage;
        }
        SafeExitRunSnapshot finished = new SafeExitRunSnapshot(
                base.runId(),
                base.exitMode(),
                base.sequenceMode(),
                base.batchLots(),
                finalState,
                base.decisionRealMtm(),
                base.shortsTotal(),
                base.shortsCompleted(),
                base.longsTotal(),
                base.longsCompleted(),
                stuckShorts,
                chaserService.snapshotsForRun(base.runId()),
                finalSummary,
                base.startedAt(),
                clock.instant()
        );
        publish(finished);
        auditService.log(
                finalState == SafeExitState.HALTED_STUCK_SHORT ? AuditSeverity.CRITICAL : AuditSeverity.INFO,
                "SAFE_EXIT",
                finalSummary
        );
        return finished;
    }

    private void publish(SafeExitRunSnapshot snapshot) {
        if (snapshot.runId().equals(abortedRunId) && snapshot.state() != SafeExitState.CANCELLED) {
            return;
        }
        latestRun.set(snapshot);
        repository.upsertRun(snapshot);
        for (Consumer<SafeExitRunSnapshot> listener : listeners) {
            listener.accept(snapshot);
        }
    }

    private static boolean isRunningState(SafeExitState state) {
        return state != SafeExitState.IDLE
                && state != SafeExitState.COMPLETED
                && state != SafeExitState.HALTED_STUCK_SHORT
                && state != SafeExitState.CANCELLED;
    }
}
