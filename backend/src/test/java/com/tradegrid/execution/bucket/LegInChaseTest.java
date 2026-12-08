package com.tradegrid.execution.bucket;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.ChaserSettingsRepository;
import com.tradegrid.persistence.EntryBucketRepository;
import com.tradegrid.persistence.SafeExitRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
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
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LegInChaseTest {

    @Mock
    private BrokerRouter brokerRouter;
    @Mock
    private RealMtmEngine realMtmEngine;
    @Mock
    private SafeExitRepository safeExitRepository;
    @Mock
    private ChaserSettingsRepository settingsRepository;
    @Mock
    private EntryBucketRepository repository;
    @Mock
    private AuditService auditService;

    @Test
    void chaseNowCompletesRestingWaveOneSellBeforeAdvancingToWaveTwo() throws Exception {
        Clock clock = Clock.systemUTC();
        LegInBroker broker = new LegInBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(settingsRepository.load()).thenReturn(ChaserConfig.defaults());
        when(realMtmEngine.getLatestDepth(100001L)).thenReturn(Optional.of(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("118.00"), 5000, 3)),
                List.of(new DepthLevel(new BigDecimal("118.50"), 5000, 3)),
                new BigDecimal("118.00"),
                clock.instant()
        )));

        SmartLimitChaserService chaserService = new SmartLimitChaserService(
                new ChaserPriceCalculator(),
                new BrokerRateLimiter(0),
                realMtmEngine,
                safeExitRepository,
                settingsRepository,
                auditService,
                clock
        );

        EntryBucketOrchestrator orchestrator = new EntryBucketOrchestrator(
                brokerRouter,
                new WavePlanner(new ScopeFilter(Set.of("NIFTY")), new ChaserPriceCalculator()),
                chaserService,
                new BrokerRateLimiter(0),
                realMtmEngine,
                repository,
                auditService,
                new ObjectMapper(),
                clock,
                20L,
                20L
        );

        CreateBucketRequest req = new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 30, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 30, new BigDecimal("125.00"), false)
                )
        );

        EntryBucketSnapshot initial = orchestrator.submitBucket(req);

        // Wait until Wave 1 Buy fills and Wave 1 Sell rests with legInAlert == true
        awaitCondition(() -> orchestrator.findBucket(initial.bucketId())
                .map(b -> b.legInAlert()
                        && b.waves().get(0).status() == WaveStatus.SELL_SUBMITTED
                        && b.waves().get(1).status() == WaveStatus.PENDING)
                .orElse(false));

        WaveLegSlice restingSell = orchestrator.findBucket(initial.bucketId()).orElseThrow()
                .waves().get(0).legs().get(1);

        // Trigger Chase Now -> modifies resting ₹125.00 Sell in place @ Best Bid ₹118.00 (without cancelling)
        boolean triggered = orchestrator.chaseLeg(initial.bucketId(), restingSell.waveLegId());
        assertThat(triggered).isTrue();

        awaitCondition(() -> orchestrator.findBucket(initial.bucketId())
                .map(b -> b.status() == BucketStatus.COMPLETED)
                .orElse(false));

        EntryBucketSnapshot completed = orchestrator.findBucket(initial.bucketId()).orElseThrow();
        assertThat(completed.waves().get(0).status()).isEqualTo(WaveStatus.COMPLETED);
        assertThat(completed.waves().get(0).legs().get(1).chaserId()).isNotBlank();
        assertThat(completed.waves().get(0).legs().get(1).limitPrice()).isEqualByComparingTo("118.00");
        assertThat(completed.waves().get(1).status()).isEqualTo(WaveStatus.COMPLETED);
        assertThat(broker.cancelledOrderIds).isEmpty();
        assertThat(broker.modifiedOrderIds).contains(restingSell.orderId());
    }

    @Test
    void chaseNowAdoptsExistingOrderInPlaceEvenWhenFetchOrderTransientlyMisses() throws Exception {
        Clock clock = Clock.systemUTC();
        LegInBroker broker = new LegInBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(settingsRepository.load()).thenReturn(ChaserConfig.defaults());
        when(realMtmEngine.getLatestDepth(100001L)).thenReturn(Optional.of(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("118.00"), 5000, 3)),
                List.of(new DepthLevel(new BigDecimal("118.50"), 5000, 3)),
                new BigDecimal("118.00"),
                clock.instant()
        )));

        SmartLimitChaserService chaserService = new SmartLimitChaserService(
                new ChaserPriceCalculator(),
                new BrokerRateLimiter(0),
                realMtmEngine,
                safeExitRepository,
                settingsRepository,
                auditService,
                clock
        );

        EntryBucketOrchestrator orchestrator = new EntryBucketOrchestrator(
                brokerRouter,
                new WavePlanner(new ScopeFilter(Set.of("NIFTY")), new ChaserPriceCalculator()),
                chaserService,
                new BrokerRateLimiter(0),
                realMtmEngine,
                repository,
                auditService,
                new ObjectMapper(),
                clock,
                20L,
                20L
        );

        CreateBucketRequest req = new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 30, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 30, new BigDecimal("125.00"), false)
                )
        );

        EntryBucketSnapshot initial = orchestrator.submitBucket(req);

        awaitCondition(() -> orchestrator.findBucket(initial.bucketId())
                .map(b -> b.legInAlert()
                        && b.waves().get(0).status() == WaveStatus.SELL_SUBMITTED
                        && b.waves().get(1).status() == WaveStatus.PENDING)
                .orElse(false));

        WaveLegSlice restingSell = orchestrator.findBucket(initial.bucketId()).orElseThrow()
                .waves().get(0).legs().get(1);

        int placesBeforeChase = broker.requests.size();
        // Simulate one transient empty fetchOrder response right when chase triggers
        broker.dropNextFetchFor(restingSell.orderId());

        boolean triggered = orchestrator.chaseLeg(initial.bucketId(), restingSell.waveLegId());
        assertThat(triggered).isTrue();

        awaitCondition(() -> orchestrator.findBucket(initial.bucketId())
                .map(b -> b.status() == BucketStatus.COMPLETED)
                .orElse(false));

        // Wave 2 adds 2 placeOrder calls (BUY + SELL); Wave 1 Sell must NOT have placed a duplicate order
        assertThat(broker.requests.size() - placesBeforeChase).isEqualTo(2);
        assertThat(broker.cancelledOrderIds).isEmpty();
        assertThat(broker.modifiedOrderIds).contains(restingSell.orderId());
    }

    private static void awaitCondition(java.util.function.BooleanSupplier cond) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("Condition timed out");
    }

    private static final class LegInBroker implements BrokerAdapter {
        private final DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        private final Clock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<String, BrokerOrder> orders = new ConcurrentHashMap<>();
        final List<OrderRequest> requests = new CopyOnWriteArrayList<>();
        final List<String> modifiedOrderIds = new CopyOnWriteArrayList<>();
        final List<String> cancelledOrderIds = new CopyOnWriteArrayList<>();
        private final Set<String> transientMissOrderIds = ConcurrentHashMap.newKeySet();

        LegInBroker(Clock clock) {
            this.clock = clock;
        }

        void dropNextFetchFor(String orderId) {
            transientMissOrderIds.add(orderId);
        }

        @Override public ExecutionMode getMode() { return ExecutionMode.PAPER; }
        @Override public boolean isConnected() { return true; }
        @Override public List<BrokerPosition> fetchOpenPositions() { return List.of(); }
        @Override public List<BrokerOrder> fetchOpenOrders() { return List.of(); }
        @Override public void subscribeDepth(Set<Long> instrumentTokens) {}
        @Override public void addDepthListener(Consumer<OrderBookSnapshot> listener) {}
        @Override public Collection<Instrument> getInstrumentMaster() { return catalog.all(); }
        @Override public Optional<Instrument> findInstrument(String sym) { return catalog.findBySymbol(sym); }

        @Override
        public Optional<BrokerOrder> fetchOrder(String orderId) {
            if (transientMissOrderIds.remove(orderId)) {
                return Optional.empty();
            }
            return Optional.ofNullable(orders.get(orderId));
        }

        @Override
        public String placeOrder(OrderRequest request) {
            requests.add(request);
            String id = "ORD-" + seq.getAndIncrement();
            // Wave 1 Sell @ 125.00 rests OPEN; chased Sell @ <= 118.00 and Wave 2 Sell (195 qty) fill immediately
            boolean restOpen = request.side() == OrderSide.SELL
                    && request.price().compareTo(new BigDecimal("118.00")) > 0
                    && request.quantity() == 1755;
            orders.put(id, new BrokerOrder(
                    id, request.tradingSymbol(), request.exchange(), request.product(),
                    request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                    restOpen ? 0 : request.quantity(),
                    restOpen ? OrderStatus.OPEN : OrderStatus.COMPLETE,
                    restOpen ? "Resting" : "Filled",
                    clock.instant()
            ));
            return id;
        }

        @Override
        public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {
            modifiedOrderIds.add(orderId);
            orders.computeIfPresent(orderId, (k, ord) -> {
                boolean fill = ord.side() == OrderSide.SELL && newPrice.compareTo(new BigDecimal("118.00")) <= 0;
                return new BrokerOrder(
                        ord.orderId(), ord.tradingSymbol(), ord.exchange(), ord.product(),
                        ord.side(), ord.orderType(), newPrice, newQuantity,
                        fill ? newQuantity : ord.filledQty(),
                        fill ? OrderStatus.COMPLETE : OrderStatus.OPEN,
                        fill ? "Filled on modify" : "Modified",
                        ord.placedAt()
                );
            });
        }

        @Override
        public void cancelOrder(String orderId) {
            cancelledOrderIds.add(orderId);
            orders.computeIfPresent(orderId, (k, ord) -> new BrokerOrder(
                    ord.orderId(), ord.tradingSymbol(), ord.exchange(), ord.product(),
                    ord.side(), ord.orderType(), ord.price(), ord.quantity(),
                    ord.filledQty(), OrderStatus.CANCELLED, "Cancelled", ord.placedAt()
            ));
        }
    }
}
