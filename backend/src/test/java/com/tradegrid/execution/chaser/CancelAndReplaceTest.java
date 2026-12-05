package com.tradegrid.execution.chaser;

import com.tradegrid.broker.BrokerAdapter;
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
import com.tradegrid.domain.ProductType;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ChaserStatus;
import com.tradegrid.execution.ExitMode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class CancelAndReplaceTest {

    private static final Instrument NIFTY_CE = new Instrument(
            100002L, "NIFTY27000CE", Exchange.NFO, "NIFTY",
            new BigDecimal("27000"), LocalDate.of(2026, 12, 10), OptionType.CE,
            75, 2500, new BigDecimal("0.05"), new BigDecimal("5000.00"), new BigDecimal("0.05")
    );

    @Test
    void cancelsAtTwentyModificationsReconcilesPartialFillAndReplacesRemainingQtyOnly() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        PartialFillBroker broker = new PartialFillBroker(clock);
        OrderBookSnapshot depth = new OrderBookSnapshot(
                NIFTY_CE.token(),
                NIFTY_CE.tradingSymbol(),
                List.of(new DepthLevel(new BigDecimal("50.00"), 3000, 3)),
                List.of(new DepthLevel(new BigDecimal("50.50"), 3000, 3)),
                new BigDecimal("50.00"),
                clock.instant()
        );

        int totalTargetQty = 27 * 75; // 2025 (27 lots)
        ChaserTask task = new ChaserTask(
                "CHS-CR-1",
                "RUN-CR",
                NIFTY_CE,
                ProductType.NRML,
                ChaserProfile.LONG_EXIT,
                ExitMode.GRACEFUL,
                totalTargetQty,
                ChaserConfig.defaults(),
                broker,
                new ChaserPriceCalculator(),
                new BrokerRateLimiter(0),
                () -> depth,
                null,
                null,
                clock
        );

        // Initial placement for 2025 qty
        task.step();
        String firstOrderId = task.getCurrentOrderId();
        assertThat(broker.placedRequests).hasSize(1);
        assertThat(broker.placedRequests.get(0).quantity()).isEqualTo(2025);

        // Simulate 10 lots (750 qty) partially filling on the first order
        broker.setFilledQty(firstOrderId, 750);

        // Drive 20 modifications (1500ms each)
        for (int i = 1; i <= 20; i++) {
            clock.advanceMillis(1500);
            task.step();
            assertThat(task.getModificationCount()).isEqualTo(i);
        }

        // On the next step at modCount == 20, Cancel-and-Replace must trigger
        task.step();

        assertThat(broker.cancelledOrderIds).containsExactly(firstOrderId);
        assertThat(broker.placedRequests).hasSize(2);

        OrderRequest replacement = broker.placedRequests.get(1);
        assertThat(replacement.quantity()).isEqualTo(1275); // 2025 - 750 = 1275 (17 lots, never 2025)
        assertThat(task.getCurrentOrderId()).isNotEqualTo(firstOrderId);
        assertThat(task.getModificationCount()).isZero();
        assertThat(task.getStatus()).isEqualTo(ChaserStatus.CHASING);
        assertThat(task.snapshot().filledQty()).isEqualTo(750);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceMillis(long ms) {
            this.current = this.current.plusMillis(ms);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }

    private static final class PartialFillBroker implements BrokerAdapter {
        private final Clock clock;
        private int seq = 1;
        final List<OrderRequest> placedRequests = new ArrayList<>();
        final List<BrokerOrder> orders = new ArrayList<>();
        final List<String> cancelledOrderIds = new ArrayList<>();

        PartialFillBroker(Clock clock) {
            this.clock = clock;
        }

        void setFilledQty(String orderId, int filledQty) {
            for (int i = 0; i < orders.size(); i++) {
                BrokerOrder o = orders.get(i);
                if (o.orderId().equals(orderId)) {
                    orders.set(i, new BrokerOrder(
                            o.orderId(), o.tradingSymbol(), o.exchange(), o.product(),
                            o.side(), o.orderType(), o.price(), o.quantity(),
                            filledQty, o.status(), o.statusMessage(), o.placedAt()
                    ));
                }
            }
        }

        @Override public ExecutionMode getMode() { return ExecutionMode.PAPER; }
        @Override public boolean isConnected() { return true; }
        @Override public List<BrokerPosition> fetchOpenPositions() { return List.of(); }
        @Override public List<BrokerOrder> fetchOpenOrders() { return orders; }
        @Override public void subscribeDepth(Set<Long> instrumentTokens) {}
        @Override public void addDepthListener(Consumer<OrderBookSnapshot> listener) {}
        @Override public Collection<Instrument> getInstrumentMaster() { return List.of(NIFTY_CE); }
        @Override public Optional<Instrument> findInstrument(String tradingSymbol) { return Optional.of(NIFTY_CE); }

        @Override
        public Optional<BrokerOrder> fetchOrder(String orderId) {
            return orders.stream().filter(o -> o.orderId().equals(orderId)).findFirst();
        }

        @Override
        public String placeOrder(OrderRequest request) {
            placedRequests.add(request);
            String id = "ORD-" + (seq++);
            orders.add(new BrokerOrder(
                    id, request.tradingSymbol(), request.exchange(), request.product(),
                    request.side(), OrderType.LIMIT, request.price(), request.quantity(),
                    0, OrderStatus.OPEN, "OPEN", clock.instant()
            ));
            return id;
        }

        @Override
        public void modifyOrder(String orderId, BigDecimal newPrice, int newQuantity) {
            for (int i = 0; i < orders.size(); i++) {
                BrokerOrder o = orders.get(i);
                if (o.orderId().equals(orderId)) {
                    orders.set(i, new BrokerOrder(
                            o.orderId(), o.tradingSymbol(), o.exchange(), o.product(),
                            o.side(), o.orderType(), newPrice, newQuantity,
                            o.filledQty(), o.status(), o.statusMessage(), o.placedAt()
                    ));
                }
            }
        }

        @Override
        public void cancelOrder(String orderId) {
            cancelledOrderIds.add(orderId);
            for (int i = 0; i < orders.size(); i++) {
                BrokerOrder o = orders.get(i);
                if (o.orderId().equals(orderId)) {
                    orders.set(i, new BrokerOrder(
                            o.orderId(), o.tradingSymbol(), o.exchange(), o.product(),
                            o.side(), o.orderType(), o.price(), o.quantity(),
                            o.filledQty(), OrderStatus.CANCELLED, "CANCELLED", o.placedAt()
                    ));
                }
            }
        }
    }
}
