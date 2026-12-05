package com.tradegrid.risk;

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
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.domain.SessionStatus;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.ExitSequenceMode;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.SafeExitState;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import com.tradegrid.mtm.FeedHealthStatus;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.ChaserSettingsRepository;
import com.tradegrid.persistence.PositionExclusionRepository;
import com.tradegrid.persistence.SafeExitRepository;
import com.tradegrid.risk.hedge.HedgeMatcher;
import com.tradegrid.risk.hedge.PositionExclusionService;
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
class HedgeMarginSafetyTest {

    private static final Instrument SHORT_CE = new Instrument(
            100001L, "NIFTY26000CE", Exchange.NFO, "NIFTY",
            new BigDecimal("26000"), LocalDate.of(2026, 12, 10), OptionType.CE,
            75, 1800, new BigDecimal("0.05"), new BigDecimal("5000.00"), new BigDecimal("0.05")
    );
    private static final Instrument LONG_CE_HEDGE = new Instrument(
            100002L, "NIFTY27000CE", Exchange.NFO, "NIFTY",
            new BigDecimal("27000"), LocalDate.of(2026, 12, 10), OptionType.CE,
            75, 1800, new BigDecimal("0.05"), new BigDecimal("5000.00"), new BigDecimal("0.05")
    );
    private static final Instrument OTHER_SHORT_PE = new Instrument(
            100003L, "NIFTY25500PE", Exchange.NFO, "NIFTY",
            new BigDecimal("25500"), LocalDate.of(2026, 12, 10), OptionType.PE,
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
    private PositionExclusionRepository exclusionRepository;
    @Mock
    private AuditService auditService;

    @Test
    void skipsExcludedShortAndMatchingLongHedgeUnlessNakedOverrideEnabled() {
        Clock clock = Clock.systemUTC();
        PositionExclusionService exclusionService = new PositionExclusionService(
                exclusionRepository, new HedgeMatcher(), auditService
        );
        HedgeTestBroker broker = new HedgeTestBroker(clock);

        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(settingsRepository.load()).thenReturn(ChaserConfig.defaults());
        when(realMtmEngine.evaluateSnapshot()).thenReturn(new MtmSnapshot(
                ExecutionMode.PAPER, true, false, SessionStatus.ACTIVE,
                BigDecimal.ZERO, BigDecimal.ZERO,
                new FeedHealthStatus(true, "LIVE", List.of(), List.of()),
                List.of(), clock.instant()
        ));
        when(realMtmEngine.getLatestDepth(OTHER_SHORT_PE.token())).thenReturn(Optional.of(depth(OTHER_SHORT_PE, "80.00")));
        when(realMtmEngine.getLatestDepth(LONG_CE_HEDGE.token())).thenReturn(Optional.of(depth(LONG_CE_HEDGE, "40.00")));

        // Case 1: Exclude Short 26000CE with override OFF -> skips 26000CE AND 27000CE, exits only 25500PE
        var res = exclusionService.setExclusion("NIFTY26000CE", true, false, broker.fetchOpenPositions());
        assertThat(res.unexcludedMatchingLongHedges()).containsExactly("NIFTY27000CE");
        assertThat(res.warningMessage()).contains("Margin safety guard active");

        SmartLimitChaserService chaserService = new SmartLimitChaserService(
                new ChaserPriceCalculator(), new BrokerRateLimiter(0), realMtmEngine,
                safeExitRepository, settingsRepository, auditService, clock
        );
        SafeExitOrchestrator orchestrator = new SafeExitOrchestrator(
                brokerRouter, new ScopeFilter(Set.of("NIFTY")), realMtmEngine,
                chaserService, safeExitRepository, auditService, clock, exclusionService
        );

        SafeExitRunSnapshot run1 = orchestrator.executeRun(initialRun("EXIT-HMS-1", clock));
        assertThat(run1.state()).isEqualTo(SafeExitState.COMPLETED);
        assertThat(broker.placedSymbols()).containsExactly("NIFTY25500PE");

        // Case 2: Enable allowNakedOverride ON -> exits 27000CE (Long hedge), still skips 26000CE
        broker.placedOrders.clear();
        exclusionService.setExclusion("NIFTY26000CE", true, true, broker.fetchOpenPositions());
        SafeExitRunSnapshot run2 = orchestrator.executeRun(initialRun("EXIT-HMS-2", clock));
        assertThat(run2.state()).isEqualTo(SafeExitState.COMPLETED);
        assertThat(broker.placedSymbols()).containsExactlyInAnyOrder("NIFTY25500PE", "NIFTY27000CE");
        assertThat(broker.placedSymbols()).doesNotContain("NIFTY26000CE");
    }

    private static SafeExitRunSnapshot initialRun(String id, Clock clock) {
        return new SafeExitRunSnapshot(
                id, ExitMode.GRACEFUL, ExitSequenceMode.ALL_SHORTS_THEN_ALL_LONGS, 5,
                SafeExitState.CANCELLING_OPEN_ORDERS, BigDecimal.ZERO, 0, 0, 0, 0,
                List.of(), List.of(), "Start", clock.instant(), null
        );
    }

    private static OrderBookSnapshot depth(Instrument inst, String price) {
        return new OrderBookSnapshot(
                inst.token(), inst.tradingSymbol(),
                List.of(new DepthLevel(new BigDecimal(price), 1000, 1)),
                List.of(new DepthLevel(new BigDecimal(price).add(new BigDecimal("0.50")), 1000, 1)),
                new BigDecimal(price), Clock.systemUTC().instant()
        );
    }

    private static final class HedgeTestBroker implements BrokerAdapter {
        private final Clock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<String, BrokerOrder> orders = new ConcurrentHashMap<>();
        final List<OrderRequest> placedOrders = new CopyOnWriteArrayList<>();

        HedgeTestBroker(Clock clock) {
            this.clock = clock;
        }

        List<String> placedSymbols() {
            return placedOrders.stream().map(OrderRequest::tradingSymbol).toList();
        }

        @Override public ExecutionMode getMode() { return ExecutionMode.PAPER; }
        @Override public boolean isConnected() { return true; }
        @Override public List<BrokerOrder> fetchOpenOrders() { return List.of(); }
        @Override public void subscribeDepth(Set<Long> instrumentTokens) {}
        @Override public void addDepthListener(Consumer<OrderBookSnapshot> listener) {}
        @Override public Collection<Instrument> getInstrumentMaster() { return List.of(SHORT_CE, LONG_CE_HEDGE, OTHER_SHORT_PE); }
        @Override public Optional<Instrument> findInstrument(String sym) { return Optional.empty(); }

        @Override
        public List<BrokerPosition> fetchOpenPositions() {
            return List.of(
                    new BrokerPosition("NIFTY26000CE", "NFO", "NRML", SHORT_CE.token(), -75, new BigDecimal("120.00"), BigDecimal.ZERO, 0, 75, SHORT_CE),
                    new BrokerPosition("NIFTY27000CE", "NFO", "NRML", LONG_CE_HEDGE.token(), 75, new BigDecimal("40.00"), BigDecimal.ZERO, 75, 0, LONG_CE_HEDGE),
                    new BrokerPosition("NIFTY25500PE", "NFO", "NRML", OTHER_SHORT_PE.token(), -75, new BigDecimal("85.00"), BigDecimal.ZERO, 0, 75, OTHER_SHORT_PE)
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
