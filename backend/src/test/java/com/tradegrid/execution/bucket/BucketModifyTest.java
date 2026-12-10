package com.tradegrid.execution.bucket;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.MarketIndexService;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.EntryBucketRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BucketModifyTest {

    @Mock
    private BrokerRouter brokerRouter;
    @Mock
    private KiteBrokerAdapter kiteBrokerAdapter;
    @Mock
    private SmartLimitChaserService chaserService;
    @Mock
    private RealMtmEngine realMtmEngine;
    @Mock
    private EntryBucketRepository repository;
    @Mock
    private AuditService auditService;

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @Test
    void updateWaitingBucketReplacesLegsAndTriggerThenFiresUpdatedOrder() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.SIMULATOR);

        MarketIndexService indexService = new MarketIndexService(kiteBrokerAdapter, brokerRouter, clock);
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26000.00"), true);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, indexService);
        BucketPriceTrigger initialTrigger = new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.ABOVE_OR_EQUAL,
                new BigDecimal("26500.00"), null, null, 30_000L
        );

        EntryBucketSnapshot created = orchestrator.submitBucket(new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 1, new BigDecimal("128.00"), false)
                ),
                initialTrigger
        ), false);
        assertThat(created.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);

        BucketPriceTrigger updatedTrigger = new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.BELOW_OR_EQUAL,
                new BigDecimal("25950.00"), null, null, 0L
        );
        EntryBucketSnapshot updated = orchestrator.updateWaitingBucket(created.bucketId(), new CreateBucketRequest(
                false,
                BucketBarrierMode.PAIRED_BY_OPTION_TYPE,
                List.of(
                        new BucketLegRequest("NIFTY25500PE", ProductType.MIS, OrderSide.BUY, 2, new BigDecimal("55.25"), false)
                ),
                updatedTrigger
        ), false);

        assertThat(updated.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);
        assertThat(updated.sequential()).isFalse();
        assertThat(updated.barrierMode()).isEqualTo(BucketBarrierMode.PAIRED_BY_OPTION_TYPE);
        assertThat(updated.waves().get(0).legs()).hasSize(1);
        assertThat(updated.waves().get(0).legs().get(0).tradingSymbol()).isEqualTo("NIFTY25500PE");
        assertThat(updated.waves().get(0).legs().get(0).lots()).isEqualTo(2);
        assertThat(updated.waves().get(0).legs().get(0).limitPrice()).isEqualByComparingTo("55.25");
        assertThat(broker.requests).isEmpty();

        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("25940.00"), true);
        orchestrator.evaluatePendingTriggers(false);

        EntryBucketSnapshot completed = orchestrator.findBucket(created.bucketId()).orElseThrow();
        assertThat(completed.status()).isEqualTo(BucketStatus.COMPLETED);
        assertThat(broker.requests).hasSize(1);
        assertThat(broker.requests.get(0).tradingSymbol()).isEqualTo("NIFTY25500PE");
        assertThat(broker.requests.get(0).price()).isEqualByComparingTo("55.25");
        assertThat(broker.requests.get(0).product()).isEqualTo(ProductType.MIS);
    }

    @Test
    void updateWaitingBucketWithoutTriggerExecutesImmediately() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.SIMULATOR);

        MarketIndexService indexService = new MarketIndexService(kiteBrokerAdapter, brokerRouter, clock);
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26000.00"), true);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, indexService);
        BucketPriceTrigger trigger = new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.ABOVE_OR_EQUAL,
                new BigDecimal("26500.00"), null, null, 30_000L
        );

        EntryBucketSnapshot created = orchestrator.submitBucket(new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("42.00"), false)),
                trigger
        ), false);

        EntryBucketSnapshot executed = orchestrator.updateWaitingBucket(created.bucketId(), new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 2, new BigDecimal("44.50"), false)),
                null
        ), false);

        assertThat(executed.status()).isEqualTo(BucketStatus.COMPLETED);
        assertThat(broker.requests).hasSize(1);
        assertThat(broker.requests.get(0).price()).isEqualByComparingTo("44.50");
        assertThat(broker.requests.get(0).quantity()).isEqualTo(130);
    }

    @Test
    void updateWaitingBucketRejectsCompletedBucket() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, null);
        EntryBucketSnapshot created = orchestrator.submitBucket(new CreateBucketRequest(
                false,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("42.00"), false)),
                null
        ), false);
        orchestrator.executeBucketSync(created.bucketId());

        assertThatThrownBy(() -> orchestrator.updateWaitingBucket(created.bucketId(), new CreateBucketRequest(
                false,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("45.00"), false)),
                null
        ), false)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void modifyPendingSellLegInPairedModeAppliesNewPriceAndLots() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        CountDownLatch buyPlacedLatch = new CountDownLatch(1);
        CountDownLatch releaseBuyLatch = new CountDownLatch(1);
        broker.holdSymbol = "NIFTY27000CE";
        broker.onPlaceHoldLatch = buyPlacedLatch;
        broker.releaseHoldLatch = releaseBuyLatch;
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, null);
        EntryBucketSnapshot created = orchestrator.submitBucket(new CreateBucketRequest(
                true,
                BucketBarrierMode.PAIRED_BY_OPTION_TYPE,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 1, new BigDecimal("128.00"), false)
                ),
                null
        ), false);

        String sellWaveLegId = created.waves().get(0).legs().stream()
                .filter(l -> l.side() == OrderSide.SELL)
                .findFirst().orElseThrow().waveLegId();

        CompletableFuture<EntryBucketSnapshot> execFuture = CompletableFuture.supplyAsync(
                () -> orchestrator.executeBucketSync(created.bucketId()));

        assertThat(buyPlacedLatch.await(3, TimeUnit.SECONDS)).isTrue();

        EntryBucketSnapshot modified = orchestrator.modifyWaveLeg(
                created.bucketId(),
                sellWaveLegId,
                new ModifyBucketLegRequest(new BigDecimal("135.50"), 2, false)
        );
        WaveLegSlice modifiedSell = modified.waves().get(0).legs().stream()
                .filter(l -> l.waveLegId().equals(sellWaveLegId))
                .findFirst().orElseThrow();
        assertThat(modifiedSell.limitPrice()).isEqualByComparingTo("135.50");
        assertThat(modifiedSell.lots()).isEqualTo(2);

        releaseBuyLatch.countDown();
        EntryBucketSnapshot done = execFuture.get(5, TimeUnit.SECONDS);
        assertThat(done.status()).isEqualTo(BucketStatus.COMPLETED);

        OrderRequest sellOrder = broker.requests.stream()
                .filter(r -> r.side() == OrderSide.SELL)
                .findFirst().orElseThrow();
        assertThat(sellOrder.price()).isEqualByComparingTo("135.50");
        assertThat(sellOrder.quantity()).isEqualTo(130);
    }

    @Test
    void modifySubmittedRestingOrderUpdatesBrokerAndCompletesAtNewValues() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        broker.keepOpenUntilModified = true;
        CountDownLatch openPlacedLatch = new CountDownLatch(1);
        broker.onOpenPlacedLatch = openPlacedLatch;
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, null);
        EntryBucketSnapshot created = orchestrator.submitBucket(new CreateBucketRequest(
                false,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("42.00"), false)),
                null
        ), false);
        String waveLegId = created.waves().get(0).legs().get(0).waveLegId();

        CompletableFuture<EntryBucketSnapshot> execFuture = CompletableFuture.supplyAsync(
                () -> orchestrator.executeBucketSync(created.bucketId()));

        assertThat(openPlacedLatch.await(3, TimeUnit.SECONDS)).isTrue();
        // Wait briefly for orchestrator to record orderId as SUBMITTED
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline) {
            WaveLegSlice s = orchestrator.findBucket(created.bucketId()).orElseThrow().waves().get(0).legs().get(0);
            if (s.status() == WaveLegStatus.SUBMITTED && s.orderId() != null) {
                break;
            }
            Thread.sleep(10L);
        }

        EntryBucketSnapshot modified = orchestrator.modifyWaveLeg(
                created.bucketId(),
                waveLegId,
                new ModifyBucketLegRequest(new BigDecimal("46.75"), 2, false)
        );
        WaveLegSlice updatedSlice = modified.waves().get(0).legs().get(0);
        assertThat(updatedSlice.limitPrice()).isEqualByComparingTo("46.75");
        assertThat(updatedSlice.lots()).isEqualTo(2);
        assertThat(broker.modifyCount.get()).isEqualTo(1);

        EntryBucketSnapshot done = execFuture.get(5, TimeUnit.SECONDS);
        assertThat(done.status()).isEqualTo(BucketStatus.COMPLETED);
        WaveLegSlice filled = done.waves().get(0).legs().get(0);
        assertThat(filled.limitPrice()).isEqualByComparingTo("46.75");
        assertThat(filled.lots()).isEqualTo(2);
        assertThat(filled.filledQty()).isEqualTo(130);
    }

    @Test
    void modifyRejectedSellLegAndRetryHaltedSellUsesUpdatedValues() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        broker.rejectSellOnce.set(true);
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, null);
        EntryBucketSnapshot created = orchestrator.submitBucket(new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 1, new BigDecimal("128.00"), false)
                ),
                null
        ), false);

        EntryBucketSnapshot halted = orchestrator.executeBucketSync(created.bucketId());
        assertThat(halted.status()).isEqualTo(BucketStatus.HALTED_NEEDS_ATTENTION);

        String sellWaveLegId = halted.waves().get(0).legs().stream()
                .filter(l -> l.side() == OrderSide.SELL)
                .findFirst().orElseThrow().waveLegId();
        String buyWaveLegId = halted.waves().get(0).legs().stream()
                .filter(l -> l.side() == OrderSide.BUY)
                .findFirst().orElseThrow().waveLegId();

        // Filled leg cannot be modified
        assertThatThrownBy(() -> orchestrator.modifyWaveLeg(
                created.bucketId(),
                buyWaveLegId,
                new ModifyBucketLegRequest(new BigDecimal("45.00"), 1, false)
        )).isInstanceOf(IllegalStateException.class);

        EntryBucketSnapshot modified = orchestrator.modifyWaveLeg(
                created.bucketId(),
                sellWaveLegId,
                new ModifyBucketLegRequest(new BigDecimal("121.00"), 2, false)
        );
        WaveLegSlice modifiedSell = modified.waves().get(0).legs().stream()
                .filter(l -> l.waveLegId().equals(sellWaveLegId))
                .findFirst().orElseThrow();
        assertThat(modifiedSell.limitPrice()).isEqualByComparingTo("121.00");
        assertThat(modifiedSell.lots()).isEqualTo(2);

        broker.rejectSellOnce.set(false);
        orchestrator.retryHaltedSell(created.bucketId());

        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            if (orchestrator.findBucket(created.bucketId()).map(b -> b.status() == BucketStatus.COMPLETED).orElse(false)) {
                break;
            }
            Thread.sleep(20L);
        }
        EntryBucketSnapshot completed = orchestrator.findBucket(created.bucketId()).orElseThrow();
        assertThat(completed.status()).isEqualTo(BucketStatus.COMPLETED);
        OrderRequest lastSell = broker.requests.get(broker.requests.size() - 1);
        assertThat(lastSell.side()).isEqualTo(OrderSide.SELL);
        assertThat(lastSell.price()).isEqualByComparingTo("121.00");
        assertThat(lastSell.quantity()).isEqualTo(130);
    }

    private EntryBucketOrchestrator newOrchestrator(Clock clock, MarketIndexService indexService) {
        return new EntryBucketOrchestrator(
                brokerRouter,
                new WavePlanner(new ScopeFilter(Set.of("NIFTY", "SENSEX", "BANKNIFTY")), new ChaserPriceCalculator()),
                chaserService,
                new BrokerRateLimiter(0),
                realMtmEngine,
                repository,
                auditService,
                new ObjectMapper(),
                clock,
                indexService,
                10L,
                10L
        );
    }

    private static final class StubBroker implements BrokerAdapter {
        private final DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        private final Clock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final AtomicInteger modifyCount = new AtomicInteger(0);
        private final Map<String, BrokerOrder> orders = new ConcurrentHashMap<>();
        private final List<OrderRequest> requests = new CopyOnWriteArrayList<>();

        volatile String holdSymbol;
        volatile CountDownLatch onPlaceHoldLatch;
        volatile CountDownLatch releaseHoldLatch;
        volatile boolean keepOpenUntilModified;
        volatile CountDownLatch onOpenPlacedLatch;
        final AtomicBoolean rejectSellOnce = new AtomicBoolean(false);

        StubBroker(Clock clock) {
            this.clock = clock;
        }

        @Override public ExecutionMode getMode() { return ExecutionMode.PAPER; }
        @Override public boolean isConnected() { return true; }
        @Override public List<BrokerPosition> fetchOpenPositions() { return List.of(); }
        @Override public List<BrokerOrder> fetchOpenOrders() {
            return orders.values().stream().filter(o -> o.status() == OrderStatus.OPEN).toList();
        }
        @Override public void subscribeDepth(Set<Long> instrumentTokens) {}
        @Override public void addDepthListener(Consumer<OrderBookSnapshot> listener) {}
        @Override public Collection<Instrument> getInstrumentMaster() { return catalog.all(); }
        @Override public Optional<Instrument> findInstrument(String sym) { return catalog.findBySymbol(sym); }
        @Override public Optional<BrokerOrder> fetchOrder(String orderId) { return Optional.ofNullable(orders.get(orderId)); }

        @Override
        public String placeOrder(OrderRequest request) {
            requests.add(request);
            if (holdSymbol != null && holdSymbol.equals(request.tradingSymbol())) {
                if (onPlaceHoldLatch != null) {
                    onPlaceHoldLatch.countDown();
                }
                if (releaseHoldLatch != null) {
                    try {
                        releaseHoldLatch.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            String id = "ORD-" + seq.getAndIncrement();
            if (rejectSellOnce.get() && request.side() == OrderSide.SELL) {
                throw new IllegalStateException("Insufficient margin");
            }
            if (keepOpenUntilModified) {
                orders.put(id, new BrokerOrder(
                        id, request.tradingSymbol(), request.exchange(), request.product(),
                        request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                        0, OrderStatus.OPEN, "Open", clock.instant()
                ));
                if (onOpenPlacedLatch != null) {
                    onOpenPlacedLatch.countDown();
                }
                return id;
            }
            orders.put(id, new BrokerOrder(
                    id, request.tradingSymbol(), request.exchange(), request.product(),
                    request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                    request.quantity(), OrderStatus.COMPLETE, "Filled", clock.instant()
            ));
            return id;
        }

        @Override
        public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {
            modifyCount.incrementAndGet();
            BrokerOrder existing = orders.get(orderId);
            if (existing != null) {
                orders.put(orderId, new BrokerOrder(
                        existing.orderId(),
                        existing.tradingSymbol(),
                        existing.exchange(),
                        existing.product(),
                        existing.side(),
                        existing.orderType(),
                        newPrice,
                        newQuantity,
                        newQuantity,
                        OrderStatus.COMPLETE,
                        "Modified & Filled",
                        clock.instant()
                ));
            }
        }

        @Override public void cancelOrder(String orderId) {}
    }
}
