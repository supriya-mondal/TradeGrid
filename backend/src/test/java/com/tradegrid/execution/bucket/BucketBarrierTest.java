package com.tradegrid.execution.bucket;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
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
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.EntryBucketRepository;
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
class BucketBarrierTest {

    @Mock
    private BrokerRouter brokerRouter;
    @Mock
    private SmartLimitChaserService chaserService;
    @Mock
    private RealMtmEngine realMtmEngine;
    @Mock
    private EntryBucketRepository repository;
    @Mock
    private AuditService auditService;

    @Test
    void bucketBarrierWaitsForBothCeAndPeBuysBeforeAnySell() throws Exception {
        Clock clock = Clock.systemUTC();
        BarrierStubBroker broker = new BarrierStubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock);
        EntryBucketSnapshot snap = orchestrator.submitBucket(ironCondorRequest(BucketBarrierMode.BUCKET_BARRIER));

        // Wait until CE Buy is filled and PE Buy is placed (resting OPEN)
        awaitCondition(() -> broker.placedSymbols().contains("NIFTY24500PE") && broker.isFilled("NIFTY27000CE"));
        Thread.sleep(100L);

        // Neither Sell leg should have been submitted while PE Buy is still OPEN
        assertThat(broker.placedSymbols()).doesNotContain("NIFTY26000CE", "NIFTY25500PE");

        // Now fill PE Buy -> both Sell legs unlock and complete
        broker.completeRestingSymbol("NIFTY24500PE");
        awaitCondition(() -> orchestrator.findBucket(snap.bucketId())
                .map(b -> b.status() == BucketStatus.COMPLETED)
                .orElse(false));

        assertThat(broker.placedSymbols()).contains("NIFTY26000CE", "NIFTY25500PE");
    }

    @Test
    void pairedByOptionTypeUnlocksCeSellImmediatelyWhenCeBuyFills() throws Exception {
        Clock clock = Clock.systemUTC();
        BarrierStubBroker broker = new BarrierStubBroker(clock);
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock);
        EntryBucketSnapshot snap = orchestrator.submitBucket(ironCondorRequest(BucketBarrierMode.PAIRED_BY_OPTION_TYPE));

        // CE Buy fills immediately -> CE Sell (NIFTY26000CE) unlocks right away while PE Buy rests
        awaitCondition(() -> broker.placedSymbols().contains("NIFTY26000CE"));
        Thread.sleep(100L);

        assertThat(broker.placedSymbols()).contains("NIFTY26000CE");
        assertThat(broker.placedSymbols()).doesNotContain("NIFTY25500PE");

        // Now fill PE Buy -> PE Sell unlocks and bucket completes
        broker.completeRestingSymbol("NIFTY24500PE");
        awaitCondition(() -> orchestrator.findBucket(snap.bucketId())
                .map(b -> b.status() == BucketStatus.COMPLETED)
                .orElse(false));

        assertThat(broker.placedSymbols()).contains("NIFTY25500PE");
    }

    private EntryBucketOrchestrator newOrchestrator(Clock clock) {
        return new EntryBucketOrchestrator(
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
    }

    private static CreateBucketRequest ironCondorRequest(BucketBarrierMode mode) {
        return new CreateBucketRequest(
                true,
                mode,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 5, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 5, new BigDecimal("128.00"), false),
                        new BucketLegRequest("NIFTY24500PE", ProductType.NRML, OrderSide.BUY, 5, new BigDecimal("35.00"), false),
                        new BucketLegRequest("NIFTY25500PE", ProductType.NRML, OrderSide.SELL, 5, new BigDecimal("95.00"), false)
                )
        );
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

    private static final class BarrierStubBroker implements BrokerAdapter {
        private final DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        private final Clock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<String, BrokerOrder> orders = new ConcurrentHashMap<>();
        private final List<OrderRequest> requests = new CopyOnWriteArrayList<>();

        BarrierStubBroker(Clock clock) {
            this.clock = clock;
        }

        List<String> placedSymbols() {
            return requests.stream().map(OrderRequest::tradingSymbol).toList();
        }

        boolean isFilled(String symbol) {
            return orders.values().stream()
                    .anyMatch(o -> o.tradingSymbol().equals(symbol) && o.status() == OrderStatus.COMPLETE);
        }

        void completeRestingSymbol(String symbol) {
            orders.replaceAll((id, ord) -> ord.tradingSymbol().equals(symbol)
                    ? new BrokerOrder(ord.orderId(), ord.tradingSymbol(), ord.exchange(), ord.product(),
                    ord.side(), ord.orderType(), ord.price(), ord.quantity(), ord.quantity(),
                    OrderStatus.COMPLETE, "Filled", ord.placedAt())
                    : ord);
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
            return Optional.ofNullable(orders.get(orderId));
        }

        @Override
        public String placeOrder(OrderRequest request) {
            requests.add(request);
            String id = "ORD-" + seq.getAndIncrement();
            // Hold PE Buy resting OPEN; fill CE Buy and all Sells immediately
            boolean holdOpen = "NIFTY24500PE".equals(request.tradingSymbol()) && request.side() == OrderSide.BUY;
            orders.put(id, new BrokerOrder(
                    id, request.tradingSymbol(), request.exchange(), request.product(),
                    request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                    holdOpen ? 0 : request.quantity(),
                    holdOpen ? OrderStatus.OPEN : OrderStatus.COMPLETE,
                    holdOpen ? "Resting" : "Filled",
                    clock.instant()
            ));
            return id;
        }

        @Override public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {}
        @Override public void cancelOrder(String orderId) {}
    }
}
