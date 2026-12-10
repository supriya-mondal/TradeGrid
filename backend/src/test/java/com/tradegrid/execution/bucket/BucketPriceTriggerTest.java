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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BucketPriceTriggerTest {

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
    void aboveOrEqualTriggerResetsOnDipAndFiresAfterFullSustain() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.SIMULATOR);

        MarketIndexService indexService = new MarketIndexService(kiteBrokerAdapter, brokerRouter, clock);
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26000.00"), true);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, indexService);
        BucketPriceTrigger trigger = new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.ABOVE_OR_EQUAL,
                new BigDecimal("26100.00"), null, null, 60_000L
        );

        EntryBucketSnapshot snap = orchestrator.submitBucket(niftySpread(trigger), false);
        assertThat(snap.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);
        assertThat(broker.placedCount()).isZero();

        // Crosses above -> sustain starts
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26120.00"), true);
        orchestrator.evaluatePendingTriggers(false);
        clock.advance(Duration.ofSeconds(40));
        orchestrator.evaluatePendingTriggers(false);

        EntryBucketSnapshot mid = orchestrator.findBucket(snap.bucketId()).orElseThrow();
        assertThat(mid.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);
        assertThat(mid.triggerState().conditionMet()).isTrue();
        assertThat(mid.triggerState().sustainedMs()).isEqualTo(40_000L);
        assertThat(broker.placedCount()).isZero();

        // Dips below -> sustain resets
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26090.00"), true);
        orchestrator.evaluatePendingTriggers(false);
        EntryBucketSnapshot dipped = orchestrator.findBucket(snap.bucketId()).orElseThrow();
        assertThat(dipped.triggerState().conditionMet()).isFalse();
        assertThat(dipped.triggerState().sustainedMs()).isZero();
        assertThat(broker.placedCount()).isZero();

        // Re-crosses and sustains full 60s -> executes
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26105.00"), true);
        orchestrator.evaluatePendingTriggers(false);
        clock.advance(Duration.ofSeconds(60));
        orchestrator.evaluatePendingTriggers(false);

        EntryBucketSnapshot completed = orchestrator.findBucket(snap.bucketId()).orElseThrow();
        assertThat(completed.status()).isEqualTo(BucketStatus.COMPLETED);
        assertThat(completed.triggerState().triggered()).isTrue();
        assertThat(broker.placedCount()).isEqualTo(2);
    }

    @Test
    void belowOrEqualTriggerExecutesSensexBasketAfterSustain() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.SIMULATOR);

        MarketIndexService indexService = new MarketIndexService(kiteBrokerAdapter, brokerRouter, clock);
        indexService.setPaperIndexPrice("SENSEX", new BigDecimal("82000.00"), true);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, indexService);
        BucketPriceTrigger trigger = new BucketPriceTrigger(
                "SENSEX", TriggerConditionType.BELOW_OR_EQUAL,
                new BigDecimal("81500.00"), null, null, 60_000L
        );

        EntryBucketSnapshot snap = orchestrator.submitBucket(new CreateBucketRequest(
                true, BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("SENSEX82000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("100.00"), false)),
                trigger
        ), false);
        assertThat(snap.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);

        indexService.setPaperIndexPrice("SENSEX", new BigDecimal("81500.00"), true);
        orchestrator.evaluatePendingTriggers(false);
        clock.advance(Duration.ofSeconds(60));
        orchestrator.evaluatePendingTriggers(false);

        EntryBucketSnapshot done = orchestrator.findBucket(snap.bucketId()).orElseThrow();
        assertThat(done.status()).isEqualTo(BucketStatus.COMPLETED);
        assertThat(broker.placedCount()).isEqualTo(1);
    }

    @Test
    void inRangeTriggerResetsWhenLeavingRangeAndFiresAfterSustainingInside() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.SIMULATOR);

        MarketIndexService indexService = new MarketIndexService(kiteBrokerAdapter, brokerRouter, clock);
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26020.00"), true);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, indexService);
        BucketPriceTrigger trigger = new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.IN_RANGE,
                null, new BigDecimal("26000.00"), new BigDecimal("26050.00"), 120_000L
        );

        EntryBucketSnapshot snap = orchestrator.submitBucket(niftySpread(trigger), false);
        assertThat(snap.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);
        assertThat(snap.triggerState().conditionMet()).isTrue();

        clock.advance(Duration.ofSeconds(90));
        orchestrator.evaluatePendingTriggers(false);
        assertThat(orchestrator.findBucket(snap.bucketId()).orElseThrow().status())
                .isEqualTo(BucketStatus.WAITING_TRIGGER);

        // Leaves range -> resets
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26060.00"), true);
        orchestrator.evaluatePendingTriggers(false);
        assertThat(orchestrator.findBucket(snap.bucketId()).orElseThrow().triggerState().sustainedMs()).isZero();

        // Re-enters and sustains full 120s
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26025.00"), true);
        orchestrator.evaluatePendingTriggers(false);
        clock.advance(Duration.ofSeconds(120));
        orchestrator.evaluatePendingTriggers(false);

        assertThat(orchestrator.findBucket(snap.bucketId()).orElseThrow().status())
                .isEqualTo(BucketStatus.COMPLETED);
        assertThat(broker.placedCount()).isEqualTo(2);
    }

    @Test
    void zeroSustainExecutesImmediatelyWhenConditionMatches() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.SIMULATOR);

        MarketIndexService indexService = new MarketIndexService(kiteBrokerAdapter, brokerRouter, clock);
        indexService.setPaperIndexPrice("NIFTY", new BigDecimal("26150.00"), true);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, indexService);
        BucketPriceTrigger trigger = new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.ABOVE_OR_EQUAL,
                new BigDecimal("26100.00"), null, null, 0L
        );

        EntryBucketSnapshot snap = orchestrator.submitBucket(niftySpread(trigger), false);
        assertThat(snap.status()).isEqualTo(BucketStatus.COMPLETED);
        assertThat(broker.placedCount()).isEqualTo(2);
    }

    @Test
    void cancelWhileWaitingPlacesZeroOrdersAndClearsBucket() {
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

        EntryBucketSnapshot snap = orchestrator.submitBucket(niftySpread(trigger), false);
        assertThat(snap.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);

        EntryBucketSnapshot cancelled = orchestrator.cancelBucket(snap.bucketId());
        assertThat(cancelled.status()).isEqualTo(BucketStatus.CANCELLED);
        assertThat(broker.placedCount()).isZero();
        assertThat(orchestrator.findBucket(snap.bucketId())).isEmpty();
    }

    @Test
    void triggerNowExecutesWaitingBucketManually() throws Exception {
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

        EntryBucketSnapshot snap = orchestrator.submitBucket(niftySpread(trigger), false);
        assertThat(snap.status()).isEqualTo(BucketStatus.WAITING_TRIGGER);

        orchestrator.triggerNow(snap.bucketId());
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            if (orchestrator.findBucket(snap.bucketId()).map(b -> b.status() == BucketStatus.COMPLETED).orElse(false)) {
                break;
            }
            Thread.sleep(20L);
        }
        assertThat(orchestrator.findBucket(snap.bucketId()).orElseThrow().status())
                .isEqualTo(BucketStatus.COMPLETED);
        assertThat(broker.placedCount()).isEqualTo(2);
    }

    @Test
    void validationRejectsInvalidTriggers() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T04:00:00Z"));
        MarketIndexService indexService = new MarketIndexService(kiteBrokerAdapter, brokerRouter, clock);
        EntryBucketOrchestrator orchestrator = newOrchestrator(clock, indexService);

        assertThatThrownBy(() -> orchestrator.submitBucket(niftySpread(new BucketPriceTrigger(
                "UNKNOWN", TriggerConditionType.ABOVE_OR_EQUAL, new BigDecimal("100"), null, null, 1000L
        )), false)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> orchestrator.submitBucket(niftySpread(new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.ABOVE_OR_EQUAL, BigDecimal.ZERO, null, null, 1000L
        )), false)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> orchestrator.submitBucket(niftySpread(new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.IN_RANGE, null, new BigDecimal("26200"), new BigDecimal("26100"), 1000L
        )), false)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> orchestrator.submitBucket(niftySpread(new BucketPriceTrigger(
                "NIFTY", TriggerConditionType.ABOVE_OR_EQUAL, new BigDecimal("26100"), null, null, -5L
        )), false)).isInstanceOf(IllegalArgumentException.class);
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

    private static CreateBucketRequest niftySpread(BucketPriceTrigger trigger) {
        return new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 1, new BigDecimal("128.00"), false)
                ),
                trigger
        );
    }

    private static final class StubBroker implements BrokerAdapter {
        private final DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        private final Clock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<String, BrokerOrder> orders = new ConcurrentHashMap<>();
        private final List<OrderRequest> requests = new CopyOnWriteArrayList<>();

        StubBroker(Clock clock) {
            this.clock = clock;
        }

        int placedCount() {
            return requests.size();
        }

        @Override public ExecutionMode getMode() { return ExecutionMode.PAPER; }
        @Override public boolean isConnected() { return true; }
        @Override public List<BrokerPosition> fetchOpenPositions() { return List.of(); }
        @Override public List<BrokerOrder> fetchOpenOrders() { return List.of(); }
        @Override public void subscribeDepth(Set<Long> instrumentTokens) {}
        @Override public void addDepthListener(Consumer<OrderBookSnapshot> listener) {}
        @Override public Collection<Instrument> getInstrumentMaster() { return catalog.all(); }
        @Override public Optional<Instrument> findInstrument(String sym) { return catalog.findBySymbol(sym); }
        @Override public Optional<BrokerOrder> fetchOrder(String orderId) { return Optional.ofNullable(orders.get(orderId)); }

        @Override
        public String placeOrder(OrderRequest request) {
            requests.add(request);
            String id = "ORD-" + seq.getAndIncrement();
            orders.put(id, new BrokerOrder(
                    id, request.tradingSymbol(), request.exchange(), request.product(),
                    request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                    request.quantity(), OrderStatus.COMPLETE, "Filled", clock.instant()
            ));
            return id;
        }

        @Override public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {}
        @Override public void cancelOrder(String orderId) {}
    }
}
