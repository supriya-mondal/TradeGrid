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
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderStatus;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
import com.tradegrid.execution.BrokerRateLimiter;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.ExitSequenceMode;
import com.tradegrid.execution.LongStartMode;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class LongChaserStepTest {

    private static final Instrument NIFTY_CE = new Instrument(
            100002L, "NIFTY27000CE", Exchange.NFO, "NIFTY",
            new BigDecimal("27000"), LocalDate.of(2026, 12, 10), OptionType.CE,
            75, 1800, new BigDecimal("0.05"), new BigDecimal("5000.00"), new BigDecimal("0.05")
    );

    @Test
    void stepsStrictlyOneTickDownEveryIntervalIgnoringBestBidCrashAndFloorsAtFivePaise() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        AtomicReference<OrderBookSnapshot> depthRef = new AtomicReference<>(depth("10.00", "10.20", clock.instant()));

        ChaserTask task = new ChaserTask(
                "CHS-LONG-1",
                "RUN-1",
                NIFTY_CE,
                ProductType.NRML,
                ChaserProfile.LONG_EXIT,
                ExitMode.GRACEFUL,
                75,
                ChaserConfig.defaults(),
                broker,
                new ChaserPriceCalculator(),
                new BrokerRateLimiter(0),
                depthRef::get,
                null,
                null,
                clock
        );

        // Initial placement at Best Bid (10.00)
        task.step();
        assertThat(task.getCurrentLimitPrice()).isEqualByComparingTo("10.00");
        assertThat(task.getModificationCount()).isZero();

        // Simulate Best Bid crashing by ₹5.00 to ₹5.00
        depthRef.set(depth("5.00", "5.20", clock.instant()));

        // Advance only 1000ms (< 1500ms step interval): should NOT reprice yet
        clock.advanceMillis(1000);
        task.step();
        assertThat(task.getCurrentLimitPrice()).isEqualByComparingTo("10.00");
        assertThat(task.getModificationCount()).isZero();

        // Advance another 500ms (= 1500ms): must step strictly 1 tick (₹0.05) to ₹9.95, NOT ₹5.00
        clock.advanceMillis(500);
        task.step();
        assertThat(task.getCurrentLimitPrice()).isEqualByComparingTo("9.95");
        assertThat(task.getModificationCount()).isEqualTo(1);

        // Next 1500ms -> ₹9.90
        clock.advanceMillis(1500);
        task.step();
        assertThat(task.getCurrentLimitPrice()).isEqualByComparingTo("9.90");
        assertThat(task.getModificationCount()).isEqualTo(2);

        // Test floor at ₹0.05 using a low-priced long chaser
        AtomicReference<OrderBookSnapshot> lowDepth = new AtomicReference<>(depth("0.10", "0.15", clock.instant()));
        ChaserTask lowTask = new ChaserTask(
                "CHS-LONG-LOW",
                "RUN-1",
                NIFTY_CE,
                ProductType.NRML,
                ChaserProfile.LONG_EXIT,
                ExitMode.GRACEFUL,
                75,
                ChaserConfig.defaults(),
                broker,
                new ChaserPriceCalculator(),
                new BrokerRateLimiter(0),
                lowDepth::get,
                null,
                null,
                clock
        );
        lowTask.step();
        assertThat(lowTask.getCurrentLimitPrice()).isEqualByComparingTo("0.10");

        clock.advanceMillis(1500);
        lowTask.step();
        assertThat(lowTask.getCurrentLimitPrice()).isEqualByComparingTo("0.05");

        // Another step cannot drop below ₹0.05
        clock.advanceMillis(1500);
        lowTask.step();
        assertThat(lowTask.getCurrentLimitPrice()).isEqualByComparingTo("0.05");
    }

    @Test
    void supportsMidPriceStartAndAggressiveFillOverride() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        StubBroker broker = new StubBroker(clock);
        ChaserConfig midConfig = new ChaserConfig(
                2, 500L, 3000L, new BigDecimal("0.02"), new BigDecimal("2.00"),
                LongStartMode.MID_PRICE, 1500L, 1, 20, new BigDecimal("0.05"),
                ExitSequenceMode.ALL_SHORTS_THEN_ALL_LONGS, 5
        );
        AtomicReference<OrderBookSnapshot> depthRef = new AtomicReference<>(depth("40.00", "42.00", clock.instant()));

        ChaserTask task = new ChaserTask(
                "CHS-LONG-MID",
                "RUN-2",
                NIFTY_CE,
                ProductType.NRML,
                ChaserProfile.LONG_EXIT,
                ExitMode.GRACEFUL,
                75,
                midConfig,
                broker,
                new ChaserPriceCalculator(),
                new BrokerRateLimiter(0),
                depthRef::get,
                null,
                null,
                clock
        );

        task.step();
        assertThat(task.getCurrentLimitPrice()).isEqualByComparingTo("41.00");

        task.requestAggressiveFill();
        task.step();
        // Best Bid (40.00) - 2 ticks (0.10) = 39.90
        assertThat(task.getCurrentLimitPrice()).isEqualByComparingTo("39.90");
    }

    private static OrderBookSnapshot depth(String bid, String ask, Instant ts) {
        return new OrderBookSnapshot(
                NIFTY_CE.token(),
                NIFTY_CE.tradingSymbol(),
                List.of(new DepthLevel(new BigDecimal(bid), 500, 1)),
                List.of(new DepthLevel(new BigDecimal(ask), 500, 1)),
                new BigDecimal(bid),
                ts
        );
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceMillis(long ms) {
            this.current = this.current.plusMillis(ms);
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

    private static final class StubBroker implements BrokerAdapter {
        private final Clock clock;
        private int seq = 1;
        private final List<BrokerOrder> orders = new ArrayList<>();

        StubBroker(Clock clock) {
            this.clock = clock;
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
        public void cancelOrder(String orderId) {}
    }
}
