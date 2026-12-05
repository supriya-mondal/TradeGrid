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
class SellRejectionRetryTest {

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
    void succeedsAfterTwoMarginLagSellRejections() {
        Clock clock = Clock.systemUTC();
        RetrySellBroker broker = new RetrySellBroker(clock, 2);
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock);
        EntryBucketSnapshot initial = orchestrator.submitBucket(spreadRequest(), false);
        EntryBucketSnapshot result = orchestrator.executeBucketSync(initial.bucketId());

        assertThat(result.status()).isEqualTo(BucketStatus.COMPLETED);
        assertThat(broker.sellAttempts.get()).isEqualTo(3);
    }

    @Test
    void haltsNeedsAttentionAfterThreeSellRejectionsKeepingLongHedgeOpen() {
        Clock clock = Clock.systemUTC();
        RetrySellBroker broker = new RetrySellBroker(clock, 5);
        when(brokerRouter.activeAdapter()).thenReturn(broker);

        EntryBucketOrchestrator orchestrator = newOrchestrator(clock);
        EntryBucketSnapshot initial = orchestrator.submitBucket(spreadRequest(), false);
        EntryBucketSnapshot result = orchestrator.executeBucketSync(initial.bucketId());

        assertThat(result.status()).isEqualTo(BucketStatus.HALTED_NEEDS_ATTENTION);
        assertThat(result.legInAlert()).isTrue();
        assertThat(broker.sellAttempts.get()).isEqualTo(3);
        // Ensure Long hedge NIFTY27000CE was NEVER sold/unwound
        assertThat(broker.placedRequests.stream()
                .filter(r -> r.tradingSymbol().equals("NIFTY27000CE") && r.side() == OrderSide.SELL))
                .isEmpty();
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
                15L,
                15L
        );
    }

    private static CreateBucketRequest spreadRequest() {
        return new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 5, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 5, new BigDecimal("128.00"), false)
                )
        );
    }

    private static final class RetrySellBroker implements BrokerAdapter {
        private final DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        private final Clock clock;
        private final int rejectCount;
        private final AtomicInteger seq = new AtomicInteger(1);
        final AtomicInteger sellAttempts = new AtomicInteger(0);
        private final Map<String, BrokerOrder> orders = new ConcurrentHashMap<>();
        final List<OrderRequest> placedRequests = new CopyOnWriteArrayList<>();

        RetrySellBroker(Clock clock, int rejectCount) {
            this.clock = clock;
            this.rejectCount = rejectCount;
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
            placedRequests.add(request);
            String id = "ORD-" + seq.getAndIncrement();
            boolean rejected = false;
            if (request.side() == OrderSide.SELL) {
                int attempt = sellAttempts.incrementAndGet();
                rejected = attempt <= rejectCount;
            }
            orders.put(id, new BrokerOrder(
                    id, request.tradingSymbol(), request.exchange(), request.product(),
                    request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                    rejected ? 0 : request.quantity(),
                    rejected ? OrderStatus.REJECTED : OrderStatus.COMPLETE,
                    rejected ? "RMS margin shortfall lag" : "Filled",
                    clock.instant()
            ));
            return id;
        }

        @Override public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {}
        @Override public void cancelOrder(String orderId) {}
    }
}
