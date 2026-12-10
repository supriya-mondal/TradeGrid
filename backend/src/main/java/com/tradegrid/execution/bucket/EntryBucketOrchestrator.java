package com.tradegrid.execution.bucket;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.config.MarketHours;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ChaserStatus;
import com.tradegrid.execution.ChaserTaskSnapshot;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.chaser.ChaserTask;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.IndexQuote;
import com.tradegrid.mtm.MarketIndexService;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.EntryBucketRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

@Service
@DependsOn("sqliteSchemaInitializer")
public class EntryBucketOrchestrator {

    private static final int MAX_SELL_RETRY_ATTEMPTS = TradeGridConstants.BUCKET_MAX_SELL_RETRIES;

    private static final class BucketRuntime {
        final String bucketId;
        volatile boolean sequential;
        volatile BucketBarrierMode barrierMode;
        final Instant createdAt;
        final List<ExecutionWaveSnapshot> waves;
        final Set<String> chaseRequestedIds = ConcurrentHashMap.newKeySet();
        volatile BucketPriceTrigger priceTrigger;
        volatile String triggerJson;
        volatile BucketStatus status;
        volatile String summary;
        volatile boolean legInAlert;
        volatile boolean cancelRequested;
        volatile boolean cleared;
        volatile Instant updatedAt;
        volatile BigDecimal lastObservedPrice;
        volatile boolean conditionMet;
        volatile Instant conditionMetSince;
        volatile long sustainedMs;
        volatile boolean triggered;
        volatile Instant triggeredAt;
        volatile String triggerStatusNote;
        volatile long lastPublishedSustainedSec = -1L;

        BucketRuntime(
                String bucketId,
                boolean sequential,
                BucketBarrierMode barrierMode,
                BucketStatus status,
                List<ExecutionWaveSnapshot> waves,
                String summary,
                Instant createdAt,
                BucketPriceTrigger priceTrigger,
                String triggerJson
        ) {
            this.bucketId = bucketId;
            this.sequential = sequential;
            this.barrierMode = barrierMode;
            this.status = status;
            this.waves = new ArrayList<>(waves);
            this.summary = summary;
            this.createdAt = createdAt;
            this.updatedAt = createdAt;
            this.priceTrigger = priceTrigger;
            this.triggerJson = triggerJson;
        }

        synchronized EntryBucketSnapshot toSnapshot() {
            BucketTriggerState triggerState = priceTrigger == null ? null : new BucketTriggerState(
                    priceTrigger,
                    lastObservedPrice,
                    conditionMet,
                    conditionMetSince,
                    sustainedMs,
                    triggered,
                    triggeredAt,
                    triggerStatusNote
            );
            return new EntryBucketSnapshot(
                    bucketId,
                    sequential,
                    barrierMode,
                    status,
                    List.copyOf(waves),
                    summary,
                    legInAlert,
                    createdAt,
                    updatedAt,
                    triggerState
            );
        }

        boolean isChaseRequested(WaveLegSlice slice) {
            return chaseRequestedIds.contains(slice.waveLegId()) || chaseRequestedIds.contains(slice.legId());
        }
    }

    private final BrokerRouter brokerRouter;
    private final WavePlanner wavePlanner;
    private final SmartLimitChaserService chaserService;
    private final BrokerRateLimiter rateLimiter;
    private final RealMtmEngine realMtmEngine;
    private final EntryBucketRepository repository;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final MarketIndexService marketIndexService;
    private final long sellRetryBackoffMs;
    private final long pollIntervalMs;

    private final Map<String, BucketRuntime> buckets = new ConcurrentHashMap<>();
    private final List<Consumer<EntryBucketSnapshot>> listeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<List<EntryBucketSnapshot>>> syncListeners = new CopyOnWriteArrayList<>();

    @Autowired
    public EntryBucketOrchestrator(
            BrokerRouter brokerRouter,
            WavePlanner wavePlanner,
            SmartLimitChaserService chaserService,
            BrokerRateLimiter rateLimiter,
            RealMtmEngine realMtmEngine,
            EntryBucketRepository repository,
            AuditService auditService,
            ObjectMapper objectMapper,
            Clock clock,
            MarketIndexService marketIndexService
    ) {
        this(brokerRouter, wavePlanner, chaserService, rateLimiter, realMtmEngine,
                repository, auditService, objectMapper, clock, marketIndexService,
                TradeGridConstants.BUCKET_SELL_RETRY_BACKOFF_MS,
                TradeGridConstants.BUCKET_POLL_INTERVAL_MS);
    }

    public EntryBucketOrchestrator(
            BrokerRouter brokerRouter,
            WavePlanner wavePlanner,
            SmartLimitChaserService chaserService,
            BrokerRateLimiter rateLimiter,
            RealMtmEngine realMtmEngine,
            EntryBucketRepository repository,
            AuditService auditService,
            ObjectMapper objectMapper,
            Clock clock,
            long sellRetryBackoffMs,
            long pollIntervalMs
    ) {
        this(brokerRouter, wavePlanner, chaserService, rateLimiter, realMtmEngine,
                repository, auditService, objectMapper, clock, null,
                sellRetryBackoffMs, pollIntervalMs);
    }

    public EntryBucketOrchestrator(
            BrokerRouter brokerRouter,
            WavePlanner wavePlanner,
            SmartLimitChaserService chaserService,
            BrokerRateLimiter rateLimiter,
            RealMtmEngine realMtmEngine,
            EntryBucketRepository repository,
            AuditService auditService,
            ObjectMapper objectMapper,
            Clock clock,
            MarketIndexService marketIndexService,
            long sellRetryBackoffMs,
            long pollIntervalMs
    ) {
        this.brokerRouter = brokerRouter;
        this.wavePlanner = wavePlanner;
        this.chaserService = chaserService;
        this.rateLimiter = rateLimiter;
        this.realMtmEngine = realMtmEngine;
        this.repository = repository;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.marketIndexService = marketIndexService;
        this.sellRetryBackoffMs = sellRetryBackoffMs;
        this.pollIntervalMs = pollIntervalMs;
    }

    @PostConstruct
    public void init() {
        int paused = repository.markRunningBucketsRecoveryPaused();
        if (paused > 0) {
            auditService.log(
                    AuditSeverity.WARN,
                    "BUCKET_RECOVERY",
                    "Marked " + paused + " in-flight Entry Bucket(s) as RECOVERY_PAUSED on startup"
            );
        }
        if (marketIndexService != null) {
            marketIndexService.addListener(quotes -> evaluatePendingTriggers(true));
        }
    }

    public void addListener(Consumer<EntryBucketSnapshot> listener) {
        listeners.add(listener);
    }

    public void addSyncListener(Consumer<List<EntryBucketSnapshot>> listener) {
        syncListeners.add(listener);
    }

    public void removeBucket(String bucketId) {
        BucketRuntime rt = buckets.get(bucketId);
        if (rt == null) {
            return;
        }
        if (rt.status == BucketStatus.RUNNING || rt.status == BucketStatus.WAITING_TRIGGER) {
            throw new IllegalStateException("Cannot remove an active bucket; cancel it first.");
        }
        buckets.remove(bucketId);
        broadcastSync();
    }

    public int clearFinishedBuckets() {
        int removed = 0;
        for (Map.Entry<String, BucketRuntime> entry : buckets.entrySet()) {
            BucketStatus st = entry.getValue().status;
            if (st != BucketStatus.RUNNING && st != BucketStatus.WAITING_TRIGGER) {
                if (buckets.remove(entry.getKey(), entry.getValue())) {
                    removed++;
                }
            }
        }
        if (removed > 0) {
            broadcastSync();
        }
        return removed;
    }

    private void broadcastSync() {
        List<EntryBucketSnapshot> current = listBuckets();
        for (Consumer<List<EntryBucketSnapshot>> listener : syncListeners) {
            listener.accept(current);
        }
    }

    public List<EntryBucketSnapshot> listBuckets() {
        return buckets.values().stream()
                .map(BucketRuntime::toSnapshot)
                .sorted(Comparator.comparing(EntryBucketSnapshot::createdAt).reversed())
                .toList();
    }

    public Optional<EntryBucketSnapshot> findBucket(String bucketId) {
        BucketRuntime rt = buckets.get(bucketId);
        return rt != null ? Optional.of(rt.toSnapshot()) : Optional.empty();
    }

    public BucketPreviewResponse preview(CreateBucketRequest request) {
        WavePlanner.PlannedBucket planned = wavePlanner.plan("PREVIEW", request, brokerRouter.activeAdapter());
        String summary = planned.summary();
        if (request.priceTrigger() != null) {
            BucketPriceTrigger normalized = validateAndNormalizeTrigger(request.priceTrigger());
            summary = summary + " · Trigger: " + normalized.describe();
        }
        return new BucketPreviewResponse(planned.waves().size(), planned.waves(), summary);
    }

    public EntryBucketSnapshot submitBucket(CreateBucketRequest request) {
        return submitBucket(request, true);
    }

    public EntryBucketSnapshot submitBucket(CreateBucketRequest request, boolean async) {
        String bucketId = "BKT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        BucketBarrierMode barrierMode = request.barrierMode() != null
                ? request.barrierMode()
                : BucketBarrierMode.BUCKET_BARRIER;
        BucketPriceTrigger trigger = request.priceTrigger() != null
                ? validateAndNormalizeTrigger(request.priceTrigger())
                : null;
        String triggerJson = trigger != null ? objectMapper.writeValueAsString(trigger) : null;

        BrokerAdapter broker = brokerRouter.activeAdapter();
        WavePlanner.PlannedBucket planned = wavePlanner.plan(bucketId, request, broker);

        Set<Long> allTokens = planned.legs().stream()
                .map(leg -> leg.instrument().token())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        if (!allTokens.isEmpty()) {
            broker.subscribeDepth(allTokens);
        }

        Instant now = clock.instant();
        BucketStatus initialStatus = trigger != null ? BucketStatus.WAITING_TRIGGER : BucketStatus.RUNNING;
        String initialSummary = trigger != null
                ? "Waiting for " + trigger.describe() + " (" + planned.summary() + ")"
                : planned.summary();

        BucketRuntime runtime = new BucketRuntime(
                bucketId,
                request.sequential(),
                barrierMode,
                initialStatus,
                planned.waves(),
                initialSummary,
                now,
                trigger,
                triggerJson
        );
        if (trigger != null) {
            runtime.triggerStatusNote = "Armed — watching " + trigger.underlying();
        }
        buckets.put(bucketId, runtime);

        repository.upsertBucket(
                bucketId,
                runtime.sequential,
                runtime.barrierMode.name(),
                runtime.status.name(),
                runtime.summary,
                now,
                now,
                triggerJson
        );
        for (WavePlanner.PlannedLeg leg : planned.legs()) {
            repository.saveLeg(
                    leg.legId(),
                    bucketId,
                    leg.instrument().tradingSymbol(),
                    leg.instrument().exchange().name(),
                    leg.request().product().name(),
                    leg.request().side().name(),
                    leg.instrument().optionType().name(),
                    leg.request().lots(),
                    leg.instrument().lotSize(),
                    leg.roundedLimitPrice(),
                    leg.request().useChaser()
            );
        }
        for (ExecutionWaveSnapshot wave : planned.waves()) {
            persistWave(bucketId, wave);
        }

        if (trigger != null) {
            auditService.log(
                    AuditSeverity.INFO,
                    "BUCKET_TRIGGER",
                    "Armed Entry Bucket " + bucketId + " on " + trigger.describe() + " (" + planned.summary() + ")"
            );
            publish(runtime);
            evaluateRuntimeTrigger(runtime, now, async);
            return runtime.toSnapshot();
        }

        auditService.log(
                AuditSeverity.INFO,
                "BUCKET",
                "Submitted Entry Bucket " + bucketId + " (" + barrierMode + "): " + planned.summary()
        );
        EntryBucketSnapshot initial = publish(runtime);

        if (async) {
            Thread.ofVirtual().name("bucket-" + bucketId).start(() -> executeBucketSync(bucketId));
        }
        return initial;
    }

    @Scheduled(fixedDelayString = "${tradegrid.bucket.trigger-eval-interval-ms:200}")
    public void scheduledEvaluateTriggers() {
        evaluatePendingTriggers(true);
    }

    public void evaluatePendingTriggers() {
        evaluatePendingTriggers(false);
    }

    public void evaluatePendingTriggers(boolean async) {
        if (marketIndexService == null) {
            return;
        }
        Instant now = clock.instant();
        for (BucketRuntime runtime : List.copyOf(buckets.values())) {
            if (runtime.status == BucketStatus.WAITING_TRIGGER) {
                evaluateRuntimeTrigger(runtime, now, async);
            }
        }
    }

    public EntryBucketSnapshot triggerNow(String bucketId) {
        BucketRuntime runtime = buckets.get(bucketId);
        if (runtime == null) {
            throw new IllegalArgumentException("Unknown bucket: " + bucketId);
        }
        Instant now = clock.instant();
        synchronized (runtime) {
            if (runtime.status != BucketStatus.WAITING_TRIGGER) {
                return runtime.toSnapshot();
            }
            runtime.status = BucketStatus.RUNNING;
            runtime.triggered = true;
            runtime.triggeredAt = now;
            runtime.triggerStatusNote = "Executed manually by trader";
            runtime.summary = "Triggered manually — executing...";
            runtime.updatedAt = now;
        }
        auditService.log(AuditSeverity.INFO, "BUCKET_TRIGGER", "Manual Execute Now triggered for " + bucketId);
        EntryBucketSnapshot snap = publish(runtime);
        Thread.ofVirtual().name("bucket-" + bucketId).start(() -> executeBucketSync(bucketId));
        return snap;
    }

    public EntryBucketSnapshot updateWaitingBucket(String bucketId, CreateBucketRequest request) {
        return updateWaitingBucket(bucketId, request, true);
    }

    public EntryBucketSnapshot updateWaitingBucket(String bucketId, CreateBucketRequest request, boolean async) {
        BucketRuntime runtime = buckets.get(bucketId);
        if (runtime == null) {
            throw new IllegalArgumentException("Unknown bucket: " + bucketId);
        }
        if (request == null) {
            throw new IllegalArgumentException("Bucket update request is required");
        }
        BucketBarrierMode barrierMode = request.barrierMode() != null
                ? request.barrierMode()
                : BucketBarrierMode.BUCKET_BARRIER;
        BucketPriceTrigger trigger = request.priceTrigger() != null
                ? validateAndNormalizeTrigger(request.priceTrigger())
                : null;
        String triggerJson = trigger != null ? objectMapper.writeValueAsString(trigger) : null;

        BrokerAdapter broker = brokerRouter.activeAdapter();
        WavePlanner.PlannedBucket planned = wavePlanner.plan(bucketId, request, broker);
        Instant now = clock.instant();

        synchronized (runtime) {
            if (runtime.status != BucketStatus.WAITING_TRIGGER || runtime.cancelRequested) {
                throw new IllegalStateException(
                        "Bucket " + bucketId + " is " + runtime.status
                                + "; full edit is only allowed while WAITING_TRIGGER. Modify individual legs instead.");
            }
            runtime.sequential = request.sequential();
            runtime.barrierMode = barrierMode;
            runtime.priceTrigger = trigger;
            runtime.triggerJson = triggerJson;
            runtime.waves.clear();
            runtime.waves.addAll(planned.waves());
            runtime.conditionMet = false;
            runtime.conditionMetSince = null;
            runtime.sustainedMs = 0L;
            runtime.lastPublishedSustainedSec = -1L;
            runtime.triggered = false;
            runtime.triggeredAt = null;
            if (trigger != null) {
                runtime.status = BucketStatus.WAITING_TRIGGER;
                runtime.summary = "Waiting for " + trigger.describe() + " (" + planned.summary() + ")";
                runtime.triggerStatusNote = "Updated — watching " + trigger.underlying();
            } else {
                runtime.status = BucketStatus.RUNNING;
                runtime.summary = planned.summary();
                runtime.triggerStatusNote = null;
            }
            runtime.updatedAt = now;
        }

        Set<Long> allTokens = planned.legs().stream()
                .map(leg -> leg.instrument().token())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        if (!allTokens.isEmpty()) {
            broker.subscribeDepth(allTokens);
        }

        repository.updateBucketDefinition(
                bucketId,
                runtime.sequential,
                runtime.barrierMode.name(),
                runtime.status.name(),
                runtime.summary,
                now,
                triggerJson
        );
        repository.deleteLegsAndWaves(bucketId);
        for (WavePlanner.PlannedLeg leg : planned.legs()) {
            repository.saveLeg(
                    leg.legId(),
                    bucketId,
                    leg.instrument().tradingSymbol(),
                    leg.instrument().exchange().name(),
                    leg.request().product().name(),
                    leg.request().side().name(),
                    leg.instrument().optionType().name(),
                    leg.request().lots(),
                    leg.instrument().lotSize(),
                    leg.roundedLimitPrice(),
                    leg.request().useChaser()
            );
        }
        for (ExecutionWaveSnapshot wave : planned.waves()) {
            persistWave(bucketId, wave);
        }

        auditService.log(
                AuditSeverity.INFO,
                "BUCKET_MODIFY",
                "Updated Entry Bucket " + bucketId + ": " + runtime.summary
        );
        EntryBucketSnapshot snap = publish(runtime);
        if (trigger != null) {
            evaluateRuntimeTrigger(runtime, now, async);
            return runtime.toSnapshot();
        }
        if (async) {
            Thread.ofVirtual().name("bucket-" + bucketId).start(() -> executeBucketSync(bucketId));
            return snap;
        }
        return executeBucketSync(bucketId);
    }

    public EntryBucketSnapshot modifyWaveLeg(String bucketId, String waveLegId, ModifyBucketLegRequest request) {
        BucketRuntime runtime = buckets.get(bucketId);
        if (runtime == null) {
            throw new IllegalArgumentException("Unknown bucket: " + bucketId);
        }
        if (request == null) {
            throw new IllegalArgumentException("Modify leg request is required");
        }

        BrokerAdapter broker = brokerRouter.activeAdapter();
        int targetWaveIdx = -1;
        WaveLegSlice targetSlice = null;

        synchronized (runtime) {
            if (runtime.status == BucketStatus.COMPLETED || runtime.status == BucketStatus.CANCELLED) {
                throw new IllegalStateException("Cannot modify leg on " + runtime.status + " bucket " + bucketId);
            }
            for (int w = 0; w < runtime.waves.size(); w++) {
                for (WaveLegSlice s : runtime.waves.get(w).legs()) {
                    if (s.waveLegId().equals(waveLegId)) {
                        targetWaveIdx = w;
                        targetSlice = s;
                        break;
                    }
                }
                if (targetSlice != null) {
                    break;
                }
            }
            if (targetSlice == null) {
                throw new IllegalArgumentException("Unknown wave leg " + waveLegId + " in bucket " + bucketId);
            }
            if (targetSlice.status() == WaveLegStatus.FILLED || targetSlice.status() == WaveLegStatus.CANCELLED) {
                throw new IllegalStateException("Cannot modify leg in status " + targetSlice.status());
            }
        }

        Instrument inst = broker.findInstrument(targetSlice.tradingSymbol()).orElse(null);
        BigDecimal tickSize = inst != null && inst.tickSize() != null
                ? inst.tickSize()
                : TradeGridConstants.TICK_SIZE;
        int lotSize = inst != null ? Math.max(1, inst.lotSize()) : Math.max(1, targetSlice.quantity() / Math.max(1, targetSlice.lots()));
        int freezeQty = inst != null && inst.freezeQty() > 0
                ? inst.freezeQty()
                : TradeGridConstants.freezeLimitFor(targetSlice.tradingSymbol());
        int maxOrderQty = TradeGridConstants.maxOrderQty(lotSize, freezeQty);

        BigDecimal targetPrice = targetSlice.limitPrice();
        if (request.limitPrice() != null) {
            if (request.limitPrice().compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("limitPrice must be > 0");
            }
            targetPrice = roundToTick(request.limitPrice(), tickSize);
            if (inst != null && inst.lowerCircuit() != null && inst.lowerCircuit().compareTo(BigDecimal.ZERO) > 0
                    && targetPrice.compareTo(inst.lowerCircuit()) < 0) {
                targetPrice = roundToTick(inst.lowerCircuit(), tickSize);
            }
            if (inst != null && inst.upperCircuit() != null && inst.upperCircuit().compareTo(BigDecimal.ZERO) > 0
                    && targetPrice.compareTo(inst.upperCircuit()) > 0) {
                targetPrice = roundToTick(inst.upperCircuit(), tickSize);
            }
        }

        int targetLots = targetSlice.lots();
        int targetQty = targetSlice.quantity();
        if (request.lots() != null) {
            if (request.lots() < 1) {
                throw new IllegalArgumentException("lots must be >= 1");
            }
            targetLots = request.lots();
            targetQty = targetLots * lotSize;
            if (targetQty <= targetSlice.filledQty()) {
                throw new IllegalArgumentException(
                        "New quantity (" + targetQty + ") must exceed filled quantity (" + targetSlice.filledQty() + ")");
            }
            if (targetQty > maxOrderQty) {
                throw new IllegalArgumentException(
                        "Quantity " + targetQty + " exceeds freeze limit (" + maxOrderQty + " / " + (maxOrderQty / lotSize) + "L)");
            }
        }

        boolean targetUseChaser = request.useChaser() != null ? request.useChaser() : targetSlice.useChaser();

        switch (targetSlice.status()) {
            case PENDING, REJECTED -> {
                String msg = "Modified: " + targetLots + "L @ ₹" + targetPrice
                        + (targetUseChaser ? " (Chaser)" : "");
                synchronized (runtime) {
                    WaveLegSlice latest = currentSliceLocked(runtime, targetWaveIdx, targetSlice);
                    updateSliceLocked(runtime, targetWaveIdx, latest.withModifiedOrder(
                            targetLots, targetQty, targetPrice, targetUseChaser, msg));
                    runtime.updatedAt = clock.instant();
                }
                if (targetUseChaser && inst != null) {
                    broker.subscribeDepth(Set.of(inst.token()));
                }
            }
            case SUBMITTED -> {
                String sliceOrderId = targetSlice.orderId();
                if (sliceOrderId != null && !sliceOrderId.isBlank()) {
                    BrokerOrder existing = broker.fetchOrder(sliceOrderId)
                            .orElseThrow(() -> new IllegalStateException("Order " + sliceOrderId + " not found"));
                    if (existing.status() != OrderStatus.OPEN) {
                        throw new IllegalStateException("Order " + sliceOrderId + " is not OPEN (status=" + existing.status() + ")");
                    }
                    int priorFilled = Math.max(0, targetSlice.filledQty() - existing.filledQty());
                    int brokerNewQty = targetQty - priorFilled;
                    if (brokerNewQty <= existing.filledQty()) {
                        throw new IllegalArgumentException(
                                "New quantity (" + brokerNewQty + ") must exceed filled quantity (" + existing.filledQty() + ")");
                    }
                    rateLimiter.acquire();
                    broker.modifyOrder(sliceOrderId, targetPrice, brokerNewQty);
                }
                synchronized (runtime) {
                    WaveLegSlice latest = currentSliceLocked(runtime, targetWaveIdx, targetSlice);
                    updateSliceLocked(runtime, targetWaveIdx, latest.withModifiedOrder(
                            targetLots, targetQty, targetPrice, targetUseChaser,
                            "Modified Limit ₹" + targetPrice + " (" + targetLots + "L)"
                    ));
                    if (targetUseChaser) {
                        runtime.chaseRequestedIds.add(latest.waveLegId());
                    }
                    runtime.updatedAt = clock.instant();
                }
            }
            case CHASING -> {
                if (request.lots() != null && request.lots() != targetSlice.lots()) {
                    throw new IllegalArgumentException("Lots cannot be modified while Smart Chaser is active; adjust limit price only.");
                }
                if (targetSlice.orderId() != null && !targetSlice.orderId().isBlank() && request.limitPrice() != null) {
                    Optional<BrokerOrder> existingOpt = broker.fetchOrder(targetSlice.orderId());
                    if (existingOpt.isPresent() && existingOpt.get().status() == OrderStatus.OPEN) {
                        rateLimiter.acquire();
                        broker.modifyOrder(targetSlice.orderId(), targetPrice, existingOpt.get().quantity());
                        chaserService.notifyManualModify(targetSlice.orderId(), targetPrice);
                    }
                }
                synchronized (runtime) {
                    WaveLegSlice latest = currentSliceLocked(runtime, targetWaveIdx, targetSlice);
                    updateSliceLocked(runtime, targetWaveIdx, latest.withModifiedOrder(
                            latest.lots(), latest.quantity(), targetPrice, latest.useChaser(),
                            "Modified Limit ₹" + targetPrice
                    ));
                    runtime.updatedAt = clock.instant();
                }
            }
            default -> throw new IllegalStateException("Cannot modify leg in status " + targetSlice.status());
        }

        auditService.log(
                AuditSeverity.INFO,
                "BUCKET_MODIFY",
                "Modified " + targetSlice.tradingSymbol() + " (" + waveLegId + ") in " + bucketId
                        + " to " + targetLots + "L @ ₹" + targetPrice
        );
        return publish(runtime);
    }

    public void notifyOrderModified(String orderId, BigDecimal newPrice, int newBrokerQty) {
        if (orderId == null || orderId.isBlank()) {
            return;
        }
        BrokerAdapter broker = brokerRouter.activeAdapter();
        for (BucketRuntime runtime : List.copyOf(buckets.values())) {
            boolean matched = false;
            synchronized (runtime) {
                for (int w = 0; w < runtime.waves.size(); w++) {
                    ExecutionWaveSnapshot wave = runtime.waves.get(w);
                    for (WaveLegSlice slice : wave.legs()) {
                        if (orderId.equals(slice.orderId())
                                && (slice.status() == WaveLegStatus.SUBMITTED || slice.status() == WaveLegStatus.CHASING)) {
                            int unitQty = Math.max(1, slice.quantity() / Math.max(1, slice.lots()));
                            Instrument inst = broker.findInstrument(slice.tradingSymbol()).orElse(null);
                            int lotSize = inst != null ? Math.max(1, inst.lotSize()) : unitQty;
                            int brokerFilled = broker.fetchOrder(orderId).map(BrokerOrder::filledQty).orElse(0);
                            int priorFilled = Math.max(0, slice.filledQty() - brokerFilled);
                            int totalQty = priorFilled + newBrokerQty;
                            int newLots = Math.max(1, totalQty / lotSize);
                            BigDecimal effectivePrice = newPrice != null ? newPrice : slice.limitPrice();
                            updateSliceLocked(runtime, w, slice.withModifiedOrder(
                                    newLots, totalQty, effectivePrice, slice.useChaser(),
                                    "Modified Limit ₹" + effectivePrice + " (" + newLots + "L)"
                            ));
                            runtime.updatedAt = clock.instant();
                            matched = true;
                        }
                    }
                }
            }
            if (matched) {
                publish(runtime);
                return;
            }
        }
    }

    private void evaluateRuntimeTrigger(BucketRuntime runtime, Instant now, boolean async) {
        if (marketIndexService == null) {
            return;
        }
        boolean shouldExecute = false;
        boolean shouldNotify = false;
        BigDecimal firedPrice = null;
        long firedSustainedMs = 0L;

        synchronized (runtime) {
            if (runtime.status != BucketStatus.WAITING_TRIGGER
                    || runtime.cancelRequested
                    || runtime.priceTrigger == null) {
                return;
            }
            BucketPriceTrigger trigger = runtime.priceTrigger;
            boolean isLiveFeed = brokerRouter != null && brokerRouter.getFeedSource() == FeedSource.LIVE_FEED;
            if (isLiveFeed && !MarketHours.isMarketOpen(now)) {
                boolean changed = runtime.conditionMet
                        || runtime.conditionMetSince != null
                        || !"Paused: Market closed".equals(runtime.triggerStatusNote);
                runtime.conditionMet = false;
                runtime.conditionMetSince = null;
                runtime.sustainedMs = 0L;
                runtime.lastPublishedSustainedSec = -1L;
                runtime.triggerStatusNote = "Paused: Market closed";
                if (changed) {
                    runtime.updatedAt = now;
                    shouldNotify = true;
                }
            } else {
                Optional<IndexQuote> quoteOpt = marketIndexService.getQuoteForUnderlying(trigger.underlying());
                boolean staleLive = isLiveFeed && quoteOpt
                        .map(q -> q.updatedAt() == null
                                || Duration.between(q.updatedAt(), now).toMillis() > TradeGridConstants.INDEX_TRIGGER_STALE_THRESHOLD_MS)
                        .orElse(true);

                if (quoteOpt.isEmpty() || quoteOpt.get().lastPrice() == null) {
                    String note = "Waiting for " + trigger.underlying() + " quote...";
                    boolean changed = runtime.conditionMet || !note.equals(runtime.triggerStatusNote);
                    runtime.conditionMet = false;
                    runtime.conditionMetSince = null;
                    runtime.sustainedMs = 0L;
                    runtime.lastPublishedSustainedSec = -1L;
                    runtime.triggerStatusNote = note;
                    if (changed) {
                        runtime.updatedAt = now;
                        shouldNotify = true;
                    }
                } else if (staleLive) {
                    String note = "Paused: " + trigger.underlying() + " quote stale";
                    boolean changed = runtime.conditionMet || !note.equals(runtime.triggerStatusNote);
                    runtime.conditionMet = false;
                    runtime.conditionMetSince = null;
                    runtime.sustainedMs = 0L;
                    runtime.lastPublishedSustainedSec = -1L;
                    runtime.triggerStatusNote = note;
                    if (changed) {
                        runtime.updatedAt = now;
                        shouldNotify = true;
                    }
                } else {
                    BigDecimal price = quoteOpt.get().lastPrice();
                    boolean priceChanged = runtime.lastObservedPrice == null
                            || runtime.lastObservedPrice.compareTo(price) != 0;
                    runtime.lastObservedPrice = price;

                    if (!trigger.matches(price)) {
                        String note = "Watching " + trigger.underlying() + " (" + price + ")";
                        boolean changed = priceChanged || runtime.conditionMet || !note.equals(runtime.triggerStatusNote);
                        runtime.conditionMet = false;
                        runtime.conditionMetSince = null;
                        runtime.sustainedMs = 0L;
                        runtime.lastPublishedSustainedSec = -1L;
                        runtime.triggerStatusNote = note;
                        if (changed) {
                            runtime.updatedAt = now;
                            shouldNotify = true;
                        }
                    } else {
                        boolean newlyMet = !runtime.conditionMet;
                        if (runtime.conditionMetSince == null) {
                            runtime.conditionMetSince = now;
                        }
                        runtime.conditionMet = true;
                        long elapsed = Math.max(0L, Duration.between(runtime.conditionMetSince, now).toMillis());
                        runtime.sustainedMs = elapsed;

                        if (elapsed >= trigger.sustainDurationMs()) {
                            runtime.status = BucketStatus.RUNNING;
                            runtime.triggered = true;
                            runtime.triggeredAt = now;
                            runtime.triggerStatusNote = "Triggered @ " + price;
                            runtime.summary = "Triggered (" + trigger.describe() + " @ " + price + ") — executing...";
                            runtime.updatedAt = now;
                            shouldExecute = true;
                            firedPrice = price;
                            firedSustainedMs = elapsed;
                        } else {
                            long secBucket = elapsed / 1000L;
                            runtime.triggerStatusNote = "Sustaining "
                                    + BucketPriceTrigger.formatDuration(elapsed)
                                    + " / "
                                    + BucketPriceTrigger.formatDuration(trigger.sustainDurationMs())
                                    + " @ " + price;
                            if (newlyMet || priceChanged || secBucket != runtime.lastPublishedSustainedSec) {
                                runtime.lastPublishedSustainedSec = secBucket;
                                runtime.updatedAt = now;
                                shouldNotify = true;
                            }
                        }
                    }
                }
            }
        }

        if (shouldExecute) {
            auditService.log(
                    AuditSeverity.INFO,
                    "BUCKET_TRIGGER",
                    "Trigger FIRED for " + runtime.bucketId + ": " + runtime.priceTrigger.describe()
                            + " (spot=" + firedPrice + ", sustained=" + firedSustainedMs + "ms)"
            );
            publish(runtime);
            if (async) {
                Thread.ofVirtual().name("bucket-" + runtime.bucketId).start(() -> executeBucketSync(runtime.bucketId));
            } else {
                executeBucketSync(runtime.bucketId);
            }
        } else if (shouldNotify) {
            notifyListeners(runtime);
        }
    }

    private static BucketPriceTrigger validateAndNormalizeTrigger(BucketPriceTrigger raw) {
        if (raw == null) {
            return null;
        }
        String underlying = MarketIndexService.normalizeUnderlyingName(raw.underlying());
        if (underlying == null) {
            throw new IllegalArgumentException("Unsupported trigger underlying: " + raw.underlying()
                    + ". Allowed: NIFTY, SENSEX, BANKNIFTY, INDIA VIX");
        }
        if (raw.condition() == null) {
            throw new IllegalArgumentException("Trigger condition is required");
        }
        if (raw.sustainDurationMs() < 0 || raw.sustainDurationMs() > TradeGridConstants.MAX_TRIGGER_SUSTAIN_MS) {
            throw new IllegalArgumentException("sustainDurationMs must be between 0 and "
                    + TradeGridConstants.MAX_TRIGGER_SUSTAIN_MS);
        }
        if (raw.condition() == TriggerConditionType.IN_RANGE) {
            if (raw.rangeMin() == null || raw.rangeMax() == null
                    || raw.rangeMin().compareTo(BigDecimal.ZERO) <= 0
                    || raw.rangeMax().compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("rangeMin and rangeMax must be > 0 for IN_RANGE trigger");
            }
            if (raw.rangeMin().compareTo(raw.rangeMax()) > 0) {
                throw new IllegalArgumentException("rangeMin must be <= rangeMax");
            }
            return new BucketPriceTrigger(
                    underlying,
                    TriggerConditionType.IN_RANGE,
                    null,
                    raw.rangeMin().setScale(2, RoundingMode.HALF_UP),
                    raw.rangeMax().setScale(2, RoundingMode.HALF_UP),
                    raw.sustainDurationMs()
            );
        }
        if (raw.thresholdPrice() == null || raw.thresholdPrice().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("thresholdPrice must be > 0");
        }
        return new BucketPriceTrigger(
                underlying,
                raw.condition(),
                raw.thresholdPrice().setScale(2, RoundingMode.HALF_UP),
                null,
                null,
                raw.sustainDurationMs()
        );
    }

    public EntryBucketSnapshot executeBucketSync(String bucketId) {
        BucketRuntime runtime = buckets.get(bucketId);
        if (runtime == null) {
            throw new IllegalArgumentException("Unknown bucket: " + bucketId);
        }
        BrokerAdapter broker = brokerRouter.activeAdapter();

        for (int w = 0; w < runtime.waves.size(); w++) {
            if (runtime.cancelRequested) {
                markRemainingCancelled(runtime, w);
                return publish(runtime);
            }

            ExecutionWaveSnapshot wave = runtime.waves.get(w);
            if (wave.status() == WaveStatus.COMPLETED) {
                continue;
            }

            boolean waveOk = executeWave(runtime, w, broker);
            recordFilledHedgeLinks(runtime);
            realMtmEngine.refreshPositions();

            if (!waveOk) {
                synchronized (runtime) {
                    if (runtime.status != BucketStatus.HALTED_NEEDS_ATTENTION) {
                        markRemainingCancelled(runtime, w);
                    }
                }
                return finalizeOrPublish(runtime);
            }
        }

        synchronized (runtime) {
            runtime.status = BucketStatus.COMPLETED;
            runtime.legInAlert = false;
            runtime.summary = "Completed all " + runtime.waves.size() + " wave(s)";
            runtime.updatedAt = clock.instant();
        }
        auditService.log(AuditSeverity.INFO, "BUCKET", "Entry Bucket " + bucketId + " COMPLETED.");
        return publish(runtime);
    }

    public boolean chaseLeg(String bucketId, String legId) {
        BucketRuntime runtime = buckets.get(bucketId);
        if (runtime == null) {
            return false;
        }
        boolean found = runtime.waves.stream()
                .flatMap(w -> w.legs().stream())
                .anyMatch(l -> l.waveLegId().equals(legId) || l.legId().equals(legId));
        if (!found) {
            return false;
        }
        runtime.chaseRequestedIds.add(legId);
        auditService.log(AuditSeverity.INFO, "BUCKET", "Chase Now requested for leg " + legId + " in " + bucketId);
        return true;
    }

    public EntryBucketSnapshot cancelBucket(String bucketId) {
        BucketRuntime runtime = buckets.get(bucketId);
        if (runtime == null) {
            throw new IllegalArgumentException("Unknown bucket: " + bucketId);
        }
        runtime.cancelRequested = true;
        chaserService.cancelAllForRun(bucketId, "Bucket cancelled by trader");
        BrokerAdapter broker = brokerRouter.activeAdapter();

        List<ExecutionWaveSnapshot> snapshotWaves;
        synchronized (runtime) {
            snapshotWaves = List.copyOf(runtime.waves);
        }
        for (ExecutionWaveSnapshot wave : snapshotWaves) {
            for (WaveLegSlice slice : wave.legs()) {
                if (slice.orderId() != null && (slice.status() == WaveLegStatus.SUBMITTED || slice.status() == WaveLegStatus.CHASING)) {
                    try {
                        broker.cancelOrder(slice.orderId());
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }

        synchronized (runtime) {
            if (runtime.status == BucketStatus.HALTED_NEEDS_ATTENTION
                    || runtime.status == BucketStatus.RUNNING
                    || runtime.status == BucketStatus.WAITING_TRIGGER
                    || runtime.status == BucketStatus.RECOVERY_PAUSED) {
                if (runtime.priceTrigger != null && !runtime.triggered) {
                    runtime.triggerStatusNote = "Cancelled before trigger";
                }
                markRemainingCancelled(runtime, 0);
            }
        }
        auditService.log(AuditSeverity.WARN, "BUCKET", "Entry Bucket " + bucketId + " cancelled by trader (filled legs retained).");
        return finalizeOrPublish(runtime);
    }

    public void notifyOrderCancelled(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return;
        }
        for (BucketRuntime runtime : List.copyOf(buckets.values())) {
            boolean matched = false;
            boolean anyActiveRemaining = false;
            synchronized (runtime) {
                for (int w = 0; w < runtime.waves.size(); w++) {
                    ExecutionWaveSnapshot wave = runtime.waves.get(w);
                    for (WaveLegSlice slice : wave.legs()) {
                        if (orderId.equals(slice.orderId())
                                && (slice.status() == WaveLegStatus.SUBMITTED || slice.status() == WaveLegStatus.CHASING)) {
                            updateSliceLocked(runtime, w, slice.withUpdated(
                                    slice.filledQty(), slice.orderId(), slice.chaserId(),
                                    WaveLegStatus.CANCELLED, slice.retryCount(), "Order cancelled"
                            ));
                            matched = true;
                        }
                    }
                }
                if (!matched) {
                    continue;
                }
                for (ExecutionWaveSnapshot wave : runtime.waves) {
                    for (WaveLegSlice slice : wave.legs()) {
                        if (slice.status() == WaveLegStatus.SUBMITTED || slice.status() == WaveLegStatus.CHASING) {
                            anyActiveRemaining = true;
                            break;
                        }
                    }
                    if (anyActiveRemaining) {
                        break;
                    }
                }
                if (!anyActiveRemaining) {
                    runtime.cancelRequested = true;
                    markRemainingCancelled(runtime, 0);
                } else {
                    runtime.updatedAt = clock.instant();
                }
            }
            if (!anyActiveRemaining) {
                auditService.log(AuditSeverity.WARN, "BUCKET",
                        "Entry Bucket " + runtime.bucketId + " cancelled (all orders cancelled).");
                finalizeOrPublish(runtime);
            } else {
                publish(runtime);
            }
            return;
        }
    }

    public EntryBucketSnapshot retryHaltedSell(String bucketId) {
        BucketRuntime runtime = buckets.get(bucketId);
        if (runtime == null) {
            throw new IllegalArgumentException("Unknown bucket: " + bucketId);
        }
        synchronized (runtime) {
            if (runtime.status != BucketStatus.HALTED_NEEDS_ATTENTION && runtime.status != BucketStatus.RECOVERY_PAUSED) {
                return runtime.toSnapshot();
            }
            runtime.status = BucketStatus.RUNNING;
            runtime.legInAlert = false;
            runtime.cancelRequested = false;
            for (int w = 0; w < runtime.waves.size(); w++) {
                ExecutionWaveSnapshot wave = runtime.waves.get(w);
                if (wave.status() == WaveStatus.HALTED_NEEDS_ATTENTION) {
                    List<WaveLegSlice> resetLegs = wave.legs().stream()
                            .map(l -> l.status() == WaveLegStatus.REJECTED
                                    ? l.withUpdated(l.filledQty(), null, null, WaveLegStatus.PENDING, 0, "Retrying Sell leg")
                                    : l)
                            .toList();
                    ExecutionWaveSnapshot resetWave = new ExecutionWaveSnapshot(
                            wave.waveId(), wave.waveIndex(), WaveStatus.BUY_FILLED, resetLegs
                    );
                    runtime.waves.set(w, resetWave);
                    persistWave(bucketId, resetWave);
                }
            }
            runtime.summary = "Retrying halted Sell leg(s)...";
            runtime.updatedAt = clock.instant();
        }
        auditService.log(AuditSeverity.INFO, "BUCKET", "Retrying halted Sell leg(s) for bucket " + bucketId);
        EntryBucketSnapshot snap = publish(runtime);
        Thread.ofVirtual().name("bucket-retry-" + bucketId).start(() -> executeBucketSync(bucketId));
        return snap;
    }

    private boolean executeWave(BucketRuntime runtime, int waveIdx, BrokerAdapter broker) {
        ExecutionWaveSnapshot wave = runtime.waves.get(waveIdx);
        if (!runtime.sequential) {
            updateWaveStatus(runtime, waveIdx, WaveStatus.BUY_SUBMITTED);
            boolean ok = runSlicesConcurrently(runtime, waveIdx, wave.legs(), broker);
            if (ok) {
                updateWaveStatus(runtime, waveIdx, WaveStatus.COMPLETED);
            }
            return ok;
        }

        if (runtime.barrierMode == BucketBarrierMode.PAIRED_BY_OPTION_TYPE) {
            return executePairedByOptionType(runtime, waveIdx, broker);
        }

        // BUCKET_BARRIER: All Buys -> 100% Fill -> All Sells
        List<WaveLegSlice> buyLegs = wave.legs().stream()
                .filter(l -> l.side() == OrderSide.BUY && l.status() != WaveLegStatus.FILLED)
                .toList();
        if (!buyLegs.isEmpty()) {
            updateWaveStatus(runtime, waveIdx, WaveStatus.BUY_SUBMITTED);
            if (!runSlicesConcurrently(runtime, waveIdx, buyLegs, broker)) {
                return false;
            }
        }

        updateWaveStatus(runtime, waveIdx, WaveStatus.BUY_FILLED);

        List<WaveLegSlice> sellLegs = runtime.waves.get(waveIdx).legs().stream()
                .filter(l -> l.side() == OrderSide.SELL && l.status() != WaveLegStatus.FILLED)
                .toList();
        if (!sellLegs.isEmpty()) {
            updateWaveStatus(runtime, waveIdx, WaveStatus.SELL_SUBMITTED);
            if (!runSlicesConcurrently(runtime, waveIdx, sellLegs, broker)) {
                return false;
            }
        }

        updateWaveStatus(runtime, waveIdx, WaveStatus.COMPLETED);
        return true;
    }

    private boolean executePairedByOptionType(BucketRuntime runtime, int waveIdx, BrokerAdapter broker) {
        updateWaveStatus(runtime, waveIdx, WaveStatus.BUY_SUBMITTED);
        ExecutionWaveSnapshot wave = runtime.waves.get(waveIdx);

        List<WaveLegSlice> ceLegs = wave.legs().stream()
                .filter(l -> l.optionType() == OptionType.CE)
                .toList();
        List<WaveLegSlice> peLegs = wave.legs().stream()
                .filter(l -> l.optionType() == OptionType.PE)
                .toList();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Boolean> ceFuture = ceLegs.isEmpty()
                    ? CompletableFuture.completedFuture(true)
                    : CompletableFuture.supplyAsync(() -> executeOptionGroup(runtime, waveIdx, ceLegs, broker), executor);
            CompletableFuture<Boolean> peFuture = peLegs.isEmpty()
                    ? CompletableFuture.completedFuture(true)
                    : CompletableFuture.supplyAsync(() -> executeOptionGroup(runtime, waveIdx, peLegs, broker), executor);

            boolean allOk = ceFuture.join() && peFuture.join();
            if (allOk) {
                updateWaveStatus(runtime, waveIdx, WaveStatus.COMPLETED);
            }
            return allOk;
        }
    }

    private boolean executeOptionGroup(
            BucketRuntime runtime,
            int waveIdx,
            List<WaveLegSlice> groupLegs,
            BrokerAdapter broker
    ) {
        List<WaveLegSlice> buys = groupLegs.stream()
                .filter(l -> l.side() == OrderSide.BUY && l.status() != WaveLegStatus.FILLED)
                .toList();
        if (!buys.isEmpty() && !runSlicesConcurrently(runtime, waveIdx, buys, broker)) {
            return false;
        }

        OptionType groupType = groupLegs.get(0).optionType();
        List<WaveLegSlice> sells;
        synchronized (runtime) {
            sells = runtime.waves.get(waveIdx).legs().stream()
                    .filter(l -> l.optionType() == groupType
                            && l.side() == OrderSide.SELL
                            && l.status() != WaveLegStatus.FILLED)
                    .toList();
        }
        if (!sells.isEmpty()) {
            synchronized (runtime) {
                ExecutionWaveSnapshot current = runtime.waves.get(waveIdx);
                if (current.status() != WaveStatus.HALTED_NEEDS_ATTENTION && current.status() != WaveStatus.CANCELLED) {
                    updateWaveStatus(runtime, waveIdx, WaveStatus.SELL_SUBMITTED);
                }
            }
            return runSlicesConcurrently(runtime, waveIdx, sells, broker);
        }
        return true;
    }

    private boolean runSlicesConcurrently(
            BucketRuntime runtime,
            int waveIdx,
            List<WaveLegSlice> slices,
            BrokerAdapter broker
    ) {
        if (slices.isEmpty()) {
            return true;
        }
        if (slices.size() == 1) {
            return executeSlice(runtime, waveIdx, slices.get(0), broker);
        }
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Boolean>> futures = slices.stream()
                    .map(slice -> CompletableFuture.supplyAsync(() -> executeSlice(runtime, waveIdx, slice, broker), executor))
                    .toList();
            boolean allOk = true;
            for (CompletableFuture<Boolean> f : futures) {
                if (!Boolean.TRUE.equals(f.join())) {
                    allOk = false;
                }
            }
            return allOk;
        }
    }

    private boolean executeSlice(
            BucketRuntime runtime,
            int waveIdx,
            WaveLegSlice initialSlice,
            BrokerAdapter broker
    ) {
        Instrument inst = broker.findInstrument(initialSlice.tradingSymbol())
                .orElseThrow(() -> new IllegalStateException("Instrument missing: " + initialSlice.tradingSymbol()));

        WaveLegSlice cur = currentSlice(runtime, waveIdx, initialSlice);
        if (cur.useChaser() || runtime.isChaseRequested(cur)) {
            return runChaserForSlice(runtime, waveIdx, cur, inst, cur.quantity(), 0, broker);
        }

        int maxAttempts = cur.side() == OrderSide.SELL ? MAX_SELL_RETRY_ATTEMPTS : 1;
        int priorFilled = cur.filledQty();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            cur = currentSlice(runtime, waveIdx, cur);
            if (cur.useChaser() || runtime.isChaseRequested(cur)) {
                return runChaserForSlice(runtime, waveIdx, cur, inst, cur.quantity() - priorFilled, priorFilled, broker);
            }
            if (runtime.cancelRequested) {
                updateSlice(runtime, waveIdx, cur.withUpdated(
                        priorFilled, cur.orderId(), null, WaveLegStatus.CANCELLED, attempt - 1, "Cancelled"
                ));
                return false;
            }

            int remainingQty = cur.quantity() - priorFilled;
            if (remainingQty <= 0) {
                updateSlice(runtime, waveIdx, cur.withUpdated(
                        cur.quantity(), cur.orderId(), null, WaveLegStatus.FILLED, attempt - 1, "Filled"
                ));
                return true;
            }

            BigDecimal submitPrice = cur.limitPrice();
            String orderId;
            try {
                rateLimiter.acquire();
                orderId = broker.placeOrder(new OrderRequest(
                        cur.tradingSymbol(),
                        inst.exchange(),
                        cur.product(),
                        cur.side(),
                        OrderType.LIMIT,
                        submitPrice,
                        remainingQty,
                        runtime.bucketId
                ));
            } catch (RuntimeException ex) {
                if (cur.side() == OrderSide.SELL
                        && attempt < maxAttempts
                        && isRetryableMarginError(ex.getMessage())) {
                    logSellRetry(runtime, waveIdx, cur, priorFilled, attempt, ex.getMessage());
                    sleepQuietly(sellRetryBackoffMs);
                    continue;
                }
                haltNeedsAttention(runtime, waveIdx, cur.withUpdated(
                        priorFilled, null, null, WaveLegStatus.REJECTED, attempt,
                        "Rejected: " + ex.getMessage()
                ));
                return false;
            }

            updateSlice(runtime, waveIdx, cur.withUpdated(
                    priorFilled, orderId, null, WaveLegStatus.SUBMITTED, attempt - 1,
                    "Limit ₹" + submitPrice + " (Attempt " + attempt + ")"
            ));

            boolean retrySell = false;
            while (true) {
                cur = currentSlice(runtime, waveIdx, cur);
                if (runtime.cancelRequested) {
                    int totalFilled = cancelAndReconcile(broker, orderId, priorFilled);
                    updateSlice(runtime, waveIdx, cur.withUpdated(
                            totalFilled, orderId, null, WaveLegStatus.CANCELLED, attempt - 1, "Cancelled by user"
                    ));
                    return false;
                }

                if (runtime.isChaseRequested(cur)) {
                    Optional<BrokerOrder> curOpt = broker.fetchOrder(orderId);
                    if (curOpt.isPresent()) {
                        BrokerOrder ord = curOpt.get();
                        int curFilled = priorFilled + ord.filledQty();
                        if (ord.status() == OrderStatus.COMPLETE || curFilled >= cur.quantity()) {
                            updateSlice(runtime, waveIdx, cur.withUpdated(
                                    cur.quantity(), orderId, null, WaveLegStatus.FILLED, attempt - 1, "Filled before chase"
                            ));
                            return true;
                        }
                        if (ord.status() == OrderStatus.OPEN) {
                            return runChaserForExistingOrder(
                                    runtime, waveIdx, cur, inst, orderId,
                                    ord.price(), ord.filledQty(), priorFilled, broker
                            );
                        }
                        if (ord.status() == OrderStatus.CANCELLED) {
                            updateSlice(runtime, waveIdx, cur.withUpdated(
                                    curFilled, orderId, null, WaveLegStatus.CANCELLED, attempt - 1, "Order cancelled before chase"
                            ));
                            return false;
                        }
                        haltNeedsAttention(runtime, waveIdx, cur.withUpdated(
                                curFilled, orderId, null, WaveLegStatus.REJECTED, attempt,
                                "Rejected before chase: " + ord.statusMessage()
                        ));
                        return false;
                    }
                    return runChaserForExistingOrder(
                            runtime, waveIdx, cur, inst, orderId,
                            cur.limitPrice(), 0, priorFilled, broker
                    );
                }

                Optional<BrokerOrder> orderOpt = broker.fetchOrder(orderId);
                if (orderOpt.isPresent()) {
                    BrokerOrder ord = orderOpt.get();
                    int totalFilled = priorFilled + ord.filledQty();
                    if (ord.status() == OrderStatus.COMPLETE || totalFilled >= cur.quantity()) {
                        updateSlice(runtime, waveIdx, cur.withUpdated(
                                cur.quantity(), orderId, null, WaveLegStatus.FILLED, attempt - 1,
                                "Filled " + cur.quantity() + " @ ₹" + cur.limitPrice()
                        ));
                        auditService.log(AuditSeverity.INFO, "BUCKET",
                                runtime.bucketId + " W" + (waveIdx + 1) + " " + cur.side() + " "
                                        + cur.lots() + "L " + cur.tradingSymbol() + " FILLED");
                        return true;
                    }

                    if (ord.status() == OrderStatus.REJECTED) {
                        if (cur.side() == OrderSide.SELL
                                && attempt < maxAttempts
                                && isRetryableMarginError(ord.statusMessage())) {
                            logSellRetry(runtime, waveIdx, cur, priorFilled, attempt, ord.statusMessage());
                            sleepQuietly(sellRetryBackoffMs);
                            retrySell = true;
                            break;
                        }
                        haltNeedsAttention(runtime, waveIdx, cur.withUpdated(
                                priorFilled, orderId, null, WaveLegStatus.REJECTED, attempt,
                                "Sell rejected: " + ord.statusMessage()
                        ));
                        return false;
                    }

                    if (ord.status() == OrderStatus.CANCELLED) {
                        updateSlice(runtime, waveIdx, cur.withUpdated(
                                totalFilled, orderId, null, WaveLegStatus.CANCELLED, attempt - 1, "Order cancelled"
                        ));
                        return false;
                    }

                    if (ord.filledQty() > 0) {
                        updateSlice(runtime, waveIdx, cur.withUpdated(
                                totalFilled, orderId, null, WaveLegStatus.SUBMITTED, attempt - 1,
                                "Partial " + totalFilled + "/" + cur.quantity()
                        ));
                    }
                }

                if (cur.side() == OrderSide.SELL && !runtime.legInAlert) {
                    synchronized (runtime) {
                        if (!runtime.legInAlert) {
                            runtime.legInAlert = true;
                            runtime.summary = "Leg-In Alert: Buy filled, Sell " + cur.tradingSymbol() + " resting at ₹" + cur.limitPrice();
                            publish(runtime);
                        }
                    }
                }

                sleepQuietly(pollIntervalMs);
            }

            if (!retrySell) {
                break;
            }
        }

        return false;
    }

    private boolean runChaserForExistingOrder(
            BucketRuntime runtime,
            int waveIdx,
            WaveLegSlice slice,
            Instrument inst,
            String existingOrderId,
            java.math.BigDecimal existingPrice,
            int existingFilledQty,
            int priorFilled,
            BrokerAdapter broker
    ) {
        ChaserProfile profile = slice.side() == OrderSide.BUY ? ChaserProfile.ENTRY_BUY : ChaserProfile.ENTRY_SELL;
        int orderQty = Math.max(1, slice.quantity() - priorFilled);
        ChaserTask task = chaserService.createTaskForExistingOrder(
                runtime.bucketId,
                inst,
                slice.product(),
                profile,
                ExitMode.GRACEFUL,
                orderQty,
                existingOrderId,
                existingPrice,
                existingFilledQty,
                broker
        );
        return executeChaserTaskForSlice(runtime, waveIdx, slice, priorFilled, task);
    }

    private boolean runChaserForSlice(
            BucketRuntime runtime,
            int waveIdx,
            WaveLegSlice slice,
            Instrument inst,
            int qty,
            int priorFilled,
            BrokerAdapter broker
    ) {
        ChaserProfile profile = slice.side() == OrderSide.BUY ? ChaserProfile.ENTRY_BUY : ChaserProfile.ENTRY_SELL;
        ChaserTask task = chaserService.createTask(
                runtime.bucketId,
                inst,
                slice.product(),
                profile,
                ExitMode.GRACEFUL,
                qty,
                broker
        );
        return executeChaserTaskForSlice(runtime, waveIdx, slice, priorFilled, task);
    }

    private boolean executeChaserTaskForSlice(
            BucketRuntime runtime,
            int waveIdx,
            WaveLegSlice slice,
            int priorFilled,
            ChaserTask task
    ) {
        ChaserTaskSnapshot initialSnap = task.snapshot();
        updateSlice(runtime, waveIdx, slice.withUpdated(
                priorFilled, initialSnap.currentOrderId(), initialSnap.chaserId(), WaveLegStatus.CHASING,
                slice.retryCount(), "Chasing " + slice.quantity() + " qty"
        ));

        ChaserTaskSnapshot result = chaserService.runToCompletion(task, () -> {
            ChaserTaskSnapshot s = task.snapshot();
            java.math.BigDecimal livePrice = s.currentLimitPrice() != null ? s.currentLimitPrice() : slice.limitPrice();
            updateSlice(runtime, waveIdx, slice.withUpdatedAndPrice(
                    priorFilled + s.filledQty(), livePrice, s.currentOrderId(), s.chaserId(), WaveLegStatus.CHASING,
                    slice.retryCount(), s.message()
            ));
        });

        int totalFilled = priorFilled + result.filledQty();
        if (result.status() == ChaserStatus.FILLED) {
            java.math.BigDecimal effectivePrice = result.currentLimitPrice() != null
                    ? result.currentLimitPrice()
                    : slice.limitPrice();
            updateSlice(runtime, waveIdx, slice.withUpdatedAndPrice(
                    slice.quantity(), effectivePrice, result.currentOrderId(), result.chaserId(), WaveLegStatus.FILLED,
                    slice.retryCount(), "Chased & Filled " + slice.quantity() + " @ ₹" + effectivePrice
            ));
            return true;
        }

        if (result.status() == ChaserStatus.CANCELLED || runtime.cancelRequested) {
            updateSlice(runtime, waveIdx, slice.withUpdated(
                    totalFilled, result.currentOrderId(), result.chaserId(), WaveLegStatus.CANCELLED,
                    slice.retryCount(), "Cancelled"
            ));
            return false;
        }

        haltNeedsAttention(runtime, waveIdx, slice.withUpdated(
                totalFilled, result.currentOrderId(), result.chaserId(), WaveLegStatus.REJECTED,
                slice.retryCount(), "Chaser halted: " + result.message()
        ));
        return false;
    }

    private int cancelAndReconcile(BrokerAdapter broker, String orderId, int priorFilled) {
        try {
            broker.cancelOrder(orderId);
        } catch (RuntimeException ignored) {
        }
        long deadline = System.currentTimeMillis() + 2000L;
        Optional<BrokerOrder> ordOpt = Optional.empty();
        while (System.currentTimeMillis() < deadline) {
            ordOpt = broker.fetchOrder(orderId);
            if (ordOpt.isEmpty() || ordOpt.get().status() != OrderStatus.OPEN) {
                break;
            }
            sleepQuietly(pollIntervalMs);
        }
        return priorFilled + ordOpt.map(BrokerOrder::filledQty).orElse(0);
    }

    private void logSellRetry(
            BucketRuntime runtime,
            int waveIdx,
            WaveLegSlice slice,
            int priorFilled,
            int attempt,
            String reason
    ) {
        String msg = "Margin-lag Sell rejection attempt " + attempt + "/" + MAX_SELL_RETRY_ATTEMPTS
                + " for " + slice.tradingSymbol() + " (" + reason + "); retrying...";
        updateSlice(runtime, waveIdx, slice.withUpdated(
                priorFilled, slice.orderId(), null, WaveLegStatus.SUBMITTED, attempt, msg
        ));
        auditService.log(AuditSeverity.WARN, "BUCKET_RETRY", runtime.bucketId + ": " + msg);
    }

    private void haltNeedsAttention(BucketRuntime runtime, int waveIdx, WaveLegSlice failedSlice) {
        synchronized (runtime) {
            updateSliceLocked(runtime, waveIdx, failedSlice);
            ExecutionWaveSnapshot wave = runtime.waves.get(waveIdx);
            ExecutionWaveSnapshot haltedWave = new ExecutionWaveSnapshot(
                    wave.waveId(), wave.waveIndex(), WaveStatus.HALTED_NEEDS_ATTENTION, wave.legs()
            );
            runtime.waves.set(waveIdx, haltedWave);
            persistWave(runtime.bucketId, haltedWave);

            runtime.status = BucketStatus.HALTED_NEEDS_ATTENTION;
            runtime.legInAlert = true;
            runtime.summary = "HALTED_NEEDS_ATTENTION: " + failedSlice.tradingSymbol()
                    + " failed (" + failedSlice.message() + "). Filled Long hedges remain safely open.";
            runtime.updatedAt = clock.instant();
        }
        auditService.log(
                AuditSeverity.CRITICAL,
                "BUCKET_HALT",
                runtime.bucketId + " HALTED_NEEDS_ATTENTION on " + failedSlice.tradingSymbol()
                        + ": " + failedSlice.message() + " (Long hedges kept open)"
        );
        publish(runtime);
    }

    private void markRemainingCancelled(BucketRuntime runtime, int startWaveIdx) {
        synchronized (runtime) {
            for (int i = startWaveIdx; i < runtime.waves.size(); i++) {
                ExecutionWaveSnapshot wave = runtime.waves.get(i);
                if (wave.status() == WaveStatus.COMPLETED) {
                    continue;
                }
                List<WaveLegSlice> updatedLegs = wave.legs().stream()
                        .map(l -> l.status() == WaveLegStatus.FILLED
                                ? l
                                : l.withUpdated(l.filledQty(), l.orderId(), l.chaserId(), WaveLegStatus.CANCELLED, l.retryCount(), "Cancelled"))
                        .toList();
                ExecutionWaveSnapshot cancelledWave = new ExecutionWaveSnapshot(
                        wave.waveId(), wave.waveIndex(), WaveStatus.CANCELLED, updatedLegs
                );
                runtime.waves.set(i, cancelledWave);
                persistWave(runtime.bucketId, cancelledWave);
            }
            runtime.status = BucketStatus.CANCELLED;
            runtime.legInAlert = false;
            runtime.summary = "Bucket cancelled (filled positions retained).";
            runtime.updatedAt = clock.instant();
        }
    }

    private void recordFilledHedgeLinks(BucketRuntime runtime) {
        Set<String> filledBuys = new LinkedHashSet<>();
        Set<String> filledSells = new LinkedHashSet<>();
        synchronized (runtime) {
            for (ExecutionWaveSnapshot wave : runtime.waves) {
                for (WaveLegSlice slice : wave.legs()) {
                    if (slice.status() == WaveLegStatus.FILLED) {
                        if (slice.side() == OrderSide.BUY) {
                            filledBuys.add(slice.tradingSymbol());
                        } else {
                            filledSells.add(slice.tradingSymbol());
                        }
                    }
                }
            }
        }
        for (String shortSym : filledSells) {
            for (String longSym : filledBuys) {
                repository.saveHedgeLink(runtime.bucketId, shortSym, longSym);
            }
        }
    }

    private void updateWaveStatus(BucketRuntime runtime, int waveIdx, WaveStatus newStatus) {
        synchronized (runtime) {
            ExecutionWaveSnapshot current = runtime.waves.get(waveIdx);
            ExecutionWaveSnapshot updated = new ExecutionWaveSnapshot(
                    current.waveId(), current.waveIndex(), newStatus, current.legs()
            );
            runtime.waves.set(waveIdx, updated);
            runtime.updatedAt = clock.instant();
            persistWave(runtime.bucketId, updated);
        }
        publish(runtime);
    }

    private WaveLegSlice currentSlice(BucketRuntime runtime, int waveIdx, WaveLegSlice fallback) {
        synchronized (runtime) {
            return currentSliceLocked(runtime, waveIdx, fallback);
        }
    }

    private WaveLegSlice currentSliceLocked(BucketRuntime runtime, int waveIdx, WaveLegSlice fallback) {
        if (waveIdx < 0 || waveIdx >= runtime.waves.size()) {
            return fallback;
        }
        for (WaveLegSlice s : runtime.waves.get(waveIdx).legs()) {
            if (s.waveLegId().equals(fallback.waveLegId())) {
                return s;
            }
        }
        return fallback;
    }

    private static BigDecimal roundToTick(BigDecimal price, BigDecimal tickSize) {
        BigDecimal tick = (tickSize != null && tickSize.compareTo(BigDecimal.ZERO) > 0)
                ? tickSize
                : TradeGridConstants.TICK_SIZE;
        return price.divide(tick, 0, RoundingMode.HALF_UP).multiply(tick);
    }

    private void updateSlice(BucketRuntime runtime, int waveIdx, WaveLegSlice updatedSlice) {
        synchronized (runtime) {
            updateSliceLocked(runtime, waveIdx, updatedSlice);
            runtime.updatedAt = clock.instant();
        }
        publish(runtime);
    }

    private void updateSliceLocked(BucketRuntime runtime, int waveIdx, WaveLegSlice updatedSlice) {
        ExecutionWaveSnapshot wave = runtime.waves.get(waveIdx);
        List<WaveLegSlice> legs = new ArrayList<>(wave.legs());
        for (int i = 0; i < legs.size(); i++) {
            if (legs.get(i).waveLegId().equals(updatedSlice.waveLegId())) {
                legs.set(i, updatedSlice);
                break;
            }
        }
        ExecutionWaveSnapshot updatedWave = new ExecutionWaveSnapshot(
                wave.waveId(), wave.waveIndex(), wave.status(), List.copyOf(legs)
        );
        runtime.waves.set(waveIdx, updatedWave);
        persistWave(runtime.bucketId, updatedWave);
    }

    private void persistWave(String bucketId, ExecutionWaveSnapshot wave) {
        String legsJson = objectMapper.writeValueAsString(wave.legs());
        repository.upsertWave(
                wave.waveId(),
                bucketId,
                wave.waveIndex(),
                wave.status().name(),
                legsJson,
                clock.instant()
        );
    }

    private static boolean hasAnyFilledQty(BucketRuntime runtime) {
        for (ExecutionWaveSnapshot wave : runtime.waves) {
            for (WaveLegSlice slice : wave.legs()) {
                if (slice.filledQty() > 0 || slice.status() == WaveLegStatus.FILLED) {
                    return true;
                }
            }
        }
        return false;
    }

    private EntryBucketSnapshot finalizeOrPublish(BucketRuntime runtime) {
        EntryBucketSnapshot snapshot;
        boolean didClear = false;
        synchronized (runtime) {
            snapshot = runtime.toSnapshot();
            if (runtime.status == BucketStatus.CANCELLED && !hasAnyFilledQty(runtime)) {
                repository.upsertBucket(
                        snapshot.bucketId(),
                        snapshot.sequential(),
                        snapshot.barrierMode().name(),
                        snapshot.status().name(),
                        snapshot.summary(),
                        snapshot.createdAt(),
                        snapshot.updatedAt()
                );
                runtime.cleared = true;
                buckets.remove(runtime.bucketId, runtime);
                didClear = true;
            }
        }
        if (didClear) {
            broadcastSync();
            return snapshot;
        }
        return publish(runtime);
    }

    private EntryBucketSnapshot publish(BucketRuntime runtime) {
        EntryBucketSnapshot snapshot = runtime.toSnapshot();
        repository.upsertBucket(
                snapshot.bucketId(),
                snapshot.sequential(),
                snapshot.barrierMode().name(),
                snapshot.status().name(),
                snapshot.summary(),
                snapshot.createdAt(),
                snapshot.updatedAt(),
                runtime.triggerJson
        );
        if (runtime.cleared) {
            return snapshot;
        }
        for (Consumer<EntryBucketSnapshot> listener : listeners) {
            listener.accept(snapshot);
        }
        return snapshot;
    }

    private void notifyListeners(BucketRuntime runtime) {
        if (runtime.cleared) {
            return;
        }
        EntryBucketSnapshot snapshot = runtime.toSnapshot();
        for (Consumer<EntryBucketSnapshot> listener : listeners) {
            listener.accept(snapshot);
        }
    }

    private static boolean isRetryableMarginError(String msg) {
        if (msg == null || msg.isBlank()) {
            return true;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("invalid") || lower.contains("closed") || lower.contains("circuit") || lower.contains("unknown instrument")) {
            return false;
        }
        return true;
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
