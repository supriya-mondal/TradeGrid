package com.tradegrid.execution.exit;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.domain.ScopeFilter;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.ExitSequenceMode;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.SafeExitState;
import com.tradegrid.execution.chaser.ChaserPriceCalculator;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.FeedHealthStatus;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.ChaserSettingsRepository;
import com.tradegrid.persistence.SafeExitRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AntiFlipReconciliationTest {

    private static final Instrument NIFTY_SHORT = new Instrument(
            100001L, "NIFTY26000CE", Exchange.NFO, "NIFTY",
            new BigDecimal("26000"), LocalDate.of(2026, 12, 10), OptionType.CE,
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
    void skipsExitOrdersWhenRacingSlOrderFillsDuringStepOneCancel() {
        Clock clock = Clock.systemUTC();
        RacingSlBroker broker = new RacingSlBroker(clock);

        when(brokerRouter.activeAdapter()).thenReturn(broker);
        when(realMtmEngine.evaluateSnapshot()).thenReturn(new MtmSnapshot(
                ExecutionMode.PAPER, true, false, com.tradegrid.domain.SessionStatus.ACTIVE,
                BigDecimal.ZERO, BigDecimal.ZERO,
                new FeedHealthStatus(true, "LIVE", List.of(), List.of()),
                List.of(), clock.instant()
        ));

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
                "EXIT-ANTIFLIP",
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

        assertThat(result.state()).isEqualTo(SafeExitState.COMPLETED);
        assertThat(broker.slCancelledCalled).isTrue();
        assertThat(broker.placedExitOrders).isEmpty();
    }

    private static final class RacingSlBroker implements BrokerAdapter {
        private final Clock clock;
        private int netQty = -75;
        private OrderStatus slStatus = OrderStatus.OPEN;
        boolean slCancelledCalled = false;
        final List<OrderRequest> placedExitOrders = new ArrayList<>();

        RacingSlBroker(Clock clock) {
            this.clock = clock;
        }

        @Override public ExecutionMode getMode() { return ExecutionMode.PAPER; }
        @Override public boolean isConnected() { return true; }
        @Override public void subscribeDepth(Set<Long> instrumentTokens) {}
        @Override public void addDepthListener(Consumer<OrderBookSnapshot> listener) {}
        @Override public Collection<Instrument> getInstrumentMaster() { return List.of(NIFTY_SHORT); }
        @Override public Optional<Instrument> findInstrument(String tradingSymbol) { return Optional.of(NIFTY_SHORT); }

        @Override
        public List<BrokerPosition> fetchOpenPositions() {
            if (netQty == 0) {
                return List.of();
            }
            return List.of(new BrokerPosition(
                    NIFTY_SHORT.tradingSymbol(), "NFO", "NRML", NIFTY_SHORT.token(),
                    netQty, new BigDecimal("120.00"), BigDecimal.ZERO, 0, Math.abs(netQty), NIFTY_SHORT
            ));
        }

        @Override
        public List<BrokerOrder> fetchOpenOrders() {
            if (slStatus != OrderStatus.OPEN) {
                return List.of();
            }
            return List.of(new BrokerOrder(
                    "SL-1", NIFTY_SHORT.tradingSymbol(), Exchange.NFO, ProductType.NRML,
                    OrderSide.BUY, OrderType.LIMIT, new BigDecimal("125.00"), 75, 0,
                    OrderStatus.OPEN, "SL working", clock.instant()
            ));
        }

        @Override
        public Optional<BrokerOrder> fetchOrder(String orderId) {
            if (!"SL-1".equals(orderId)) {
                return Optional.empty();
            }
            return Optional.of(new BrokerOrder(
                    "SL-1", NIFTY_SHORT.tradingSymbol(), Exchange.NFO, ProductType.NRML,
                    OrderSide.BUY, OrderType.LIMIT, new BigDecimal("125.00"), 75,
                    slStatus == OrderStatus.COMPLETE ? 75 : 0,
                    slStatus, "SL status", clock.instant()
            ));
        }

        @Override
        public String placeOrder(OrderRequest request) {
            placedExitOrders.add(request);
            return "EXIT-ORD-1";
        }

        @Override public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {}

        @Override
        public void cancelOrder(String orderId) {
            if ("SL-1".equals(orderId)) {
                slCancelledCalled = true;
                // Simulate SL filling in-flight before cancel takes effect
                slStatus = OrderStatus.COMPLETE;
                netQty = 0;
            }
        }
    }
}
