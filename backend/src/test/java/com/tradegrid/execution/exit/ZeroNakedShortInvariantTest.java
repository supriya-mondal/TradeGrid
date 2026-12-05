package com.tradegrid.execution.exit;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.ExitSequenceMode;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.SafeExitState;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.ChaserSettingsRepository;
import com.tradegrid.persistence.SafeExitRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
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
class ZeroNakedShortInvariantTest {

    private static final Instrument SHORT_OK = new Instrument(
            100001L, "NIFTY26000CE", Exchange.NFO, "NIFTY",
            new BigDecimal("26000"), LocalDate.of(2026, 12, 10), OptionType.CE,
            75, 1800, new BigDecimal("0.05"), new BigDecimal("5000.00"), new BigDecimal("0.05")
    );
    private static final Instrument SHORT_REJECTED = new Instrument(
            100003L, "NIFTY25500PE", Exchange.NFO, "NIFTY",
            new BigDecimal("25500"), LocalDate.of(2026, 12, 10), OptionType.PE,
            75, 1800, new BigDecimal("0.05"), new BigDecimal("5000.00"), new BigDecimal("0.05")
    );
    private static final Instrument LONG_HEDGE = new Instrument(
            100002L, "NIFTY27000CE", Exchange.NFO, "NIFTY",
            new BigDecimal("27000"), LocalDate.of(2026, 12, 10), OptionType.CE,
            75, 1800, new BigDecimal("0.05"), new BigDecimal("5000.00"), new BigDecimal("0.05")
    );

    @Mock
    private BrokerRouter brokerRouter;
    @Mock
    private RealMtmEngine realMtmEngine;
    @Mock
    private SafeExitRepository safeExitRepository;
    @Mock
    private ChaserSettingsRepository settingsRepository;
    @Mock
    private AuditService auditService;

    @Test
    void haltsAllLongExitsWhenOneShortLegIsRejected() {
        Clock clock = Clock.systemUTC();
        MixedShortBroker broker = new MixedShortBroker(clock);

        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(settingsRepository.load()).thenReturn(ChaserConfig.defaults());
        when(realMtmEngine.getLatestDepth(SHORT_OK.token())).thenReturn(Optional.of(depthFor(SHORT_OK, "100.00")));
        when(realMtmEngine.getLatestDepth(SHORT_REJECTED.token())).thenReturn(Optional.of(depthFor(SHORT_REJECTED, "90.00")));

        SmartLimitChaserService chaserService = new SmartLimitChaserService(
                new ChaserPriceCalculator(),
                new BrokerRateLimiter(0),
                realMtmEngine,
                safeExitRepository,
                settingsRepository,
                auditService,
                clock
        );

        SafeExitOrchestrator orchestrator = new SafeExitOrchestrator(
                brokerRouter,
                new ScopeFilter(Set.of("NIFTY")),
                realMtmEngine,
                chaserService,
                safeExitRepository,
                auditService,
                clock
        );

        SafeExitRunSnapshot initial = new SafeExitRunSnapshot(
                "EXIT-ZNS",
                ExitMode.GRACEFUL,
                ExitSequenceMode.ALL_SHORTS_THEN_ALL_LONGS,
                5,
                SafeExitState.CANCELLING_OPEN_ORDERS,
                BigDecimal.ZERO,
                0, 0, 0, 0,
                List.of(), List.of(),
                "Starting", clock.instant(), null
        );

        SafeExitRunSnapshot result = orchestrator.executeRun(initial);

        assertThat(result.state()).isEqualTo(SafeExitState.HALTED_STUCK_SHORT);
        assertThat(result.stuckShorts()).containsExactly("NIFTY25500PE");
        assertThat(broker.placedOrders.stream()
                .filter(r -> r.tradingSymbol().equals("NIFTY27000CE") && r.side() == OrderSide.SELL))
                .isEmpty();
    }

    private static OrderBookSnapshot depthFor(Instrument inst, String price) {
        return new OrderBookSnapshot(
                inst.token(),
                inst.tradingSymbol(),
                List.of(new DepthLevel(new BigDecimal(price), 1000, 2)),
                List.of(new DepthLevel(new BigDecimal(price).add(new BigDecimal("0.50")), 1000, 2)),
                new BigDecimal(price),
                Clock.systemUTC().instant()
        );
    }

    private static final class MixedShortBroker implements BrokerAdapter {
        private final Clock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<String, BrokerOrder> orders = new ConcurrentHashMap<>();
        final List<OrderRequest> placedOrders = new CopyOnWriteArrayList<>();

        MixedShortBroker(Clock clock) {
            this.clock = clock;
        }

        @Override public ExecutionMode getMode() { return ExecutionMode.PAPER; }
        @Override public boolean isConnected() { return true; }
        @Override public List<BrokerOrder> fetchOpenOrders() { return List.of(); }
        @Override public void subscribeDepth(Set<Long> instrumentTokens) {}
        @Override public void addDepthListener(Consumer<OrderBookSnapshot> listener) {}
        @Override public Collection<Instrument> getInstrumentMaster() { return List.of(SHORT_OK, SHORT_REJECTED, LONG_HEDGE); }
        @Override public Optional<Instrument> findInstrument(String sym) { return Optional.empty(); }

        @Override
        public List<BrokerPosition> fetchOpenPositions() {
            return List.of(
                    new BrokerPosition("NIFTY26000CE", "NFO", "NRML", SHORT_OK.token(), -75, new BigDecimal("110.00"), BigDecimal.ZERO, 0, 75, SHORT_OK),
                    new BrokerPosition("NIFTY25500PE", "NFO", "NRML", SHORT_REJECTED.token(), -75, new BigDecimal("95.00"), BigDecimal.ZERO, 0, 75, SHORT_REJECTED),
                    new BrokerPosition("NIFTY27000CE", "NFO", "NRML", LONG_HEDGE.token(), 75, new BigDecimal("40.00"), BigDecimal.ZERO, 75, 0, LONG_HEDGE)
            );
        }

        @Override
        public Optional<BrokerOrder> fetchOrder(String orderId) {
            return Optional.ofNullable(orders.get(orderId));
        }

        @Override
        public String placeOrder(OrderRequest request) {
            placedOrders.add(request);
            String id = "ORD-" + seq.getAndIncrement();
            boolean reject = "NIFTY25500PE".equals(request.tradingSymbol());
            orders.put(id, new BrokerOrder(
                    id, request.tradingSymbol(), request.exchange(), request.product(),
                    request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                    reject ? 0 : request.quantity(),
                    reject ? OrderStatus.REJECTED : OrderStatus.COMPLETE,
                    reject ? "Simulated margin reject" : "Filled",
                    clock.instant()
            ));
            return id;
        }

        @Override public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {}
        @Override public void cancelOrder(String orderId) {}
    }
}
