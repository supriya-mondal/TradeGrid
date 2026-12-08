package com.tradegrid.broker.kite;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.Exchange;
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
import com.tradegrid.execution.ChaserProfile;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.chaser.ChaserTask;
import com.tradegrid.execution.chaser.SmartLimitChaserService;
import com.tradegrid.mtm.DepthSweepCalculator;
import com.tradegrid.mtm.MtmSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import com.tradegrid.persistence.KiteSessionRepository;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Position;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class KiteLiveFixesTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-kite-live-fixes-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private SmartLimitChaserService chaserService;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetPaper() {
        paperBrokerAdapter.clearPositions();
    }

    @Test
    void resolveRealisedPnlHandlesKiteZeroRealisedOnClosedAndPartialPositions() {
        // 1. Closed position where Kite sets realised=0.0 but pnl=4550.0
        Position closedWithPnl = new Position();
        closedWithPnl.netQuantity = 0;
        closedWithPnl.realised = 0.0;
        closedWithPnl.pnl = 4550.0;
        assertThat(KiteBrokerAdapter.resolveRealisedPnl(closedWithPnl)).isEqualByComparingTo("4550.00");

        // 2. Closed position where both realised=0.0 and pnl=0.0 -> sellValue - buyValue
        Position closedWithValues = new Position();
        closedWithValues.netQuantity = 0;
        closedWithValues.realised = 0.0;
        closedWithValues.pnl = 0.0;
        closedWithValues.buyQuantity = 65;
        closedWithValues.sellQuantity = 65;
        closedWithValues.buyValue = 15000.0;
        closedWithValues.sellValue = 20000.0;
        assertThat(KiteBrokerAdapter.resolveRealisedPnl(closedWithValues)).isEqualByComparingTo("5000.00");

        // 3. Partially closed open position (bought 130 @ 100, sold 65 @ 120 -> 65 closed -> +1300.00)
        Position partialOpen = new Position();
        partialOpen.netQuantity = 65;
        partialOpen.realised = 0.0;
        partialOpen.buyQuantity = 130;
        partialOpen.sellQuantity = 65;
        partialOpen.buyPrice = 100.0;
        partialOpen.sellPrice = 120.0;
        assertThat(KiteBrokerAdapter.resolveRealisedPnl(partialOpen)).isEqualByComparingTo("1300.00");

        // 4. Open untouched position -> 0.00
        Position untouchedOpen = new Position();
        untouchedOpen.netQuantity = 65;
        untouchedOpen.realised = 0.0;
        untouchedOpen.buyQuantity = 65;
        untouchedOpen.sellQuantity = 0;
        untouchedOpen.buyPrice = 100.0;
        untouchedOpen.sellPrice = 0.0;
        assertThat(KiteBrokerAdapter.resolveRealisedPnl(untouchedOpen)).isEqualByComparingTo("0.00");
    }

    @Test
    void refreshPositionsSwapsAtomicallySoConcurrentSnapshotNeverSeesEmptyPositions() throws Exception {
        DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        Instrument inst = catalog.findBySymbol("NIFTY26000CE").orElseThrow();
        BrokerPosition pos = new BrokerPosition(
                "NIFTY26000CE", "NFO", "NRML", inst.token(), -65,
                new BigDecimal("120.00"), BigDecimal.ZERO, 0, 65,
                BigDecimal.ZERO, new BigDecimal("120.00"), inst
        );

        BrokerRouter router = mock(BrokerRouter.class);
        BrokerAdapter adapter = mock(BrokerAdapter.class);
        when(router.activeAdapter()).thenReturn(adapter);
        when(router.getMode()).thenReturn(ExecutionMode.LIVE);
        when(router.getFeedSource()).thenReturn(FeedSource.LIVE_FEED);
        when(adapter.isConnected()).thenReturn(true);
        when(adapter.fetchOpenPositions()).thenReturn(List.of(pos));

        TradeGridProperties props = new TradeGridProperties(
                ExecutionMode.LIVE,
                new TradeGridProperties.KiteProperties("", "", "http://localhost:9091", ""),
                new TradeGridProperties.MtmProperties(3000L, 500L),
                new TradeGridProperties.StreamProperties(50L),
                new TradeGridProperties.ScopeProperties(List.of("NIFTY")),
                new TradeGridProperties.PaperProperties(500L)
        );
        RealMtmEngine engine = new RealMtmEngine(
                Clock.systemUTC(),
                router,
                null,
                new DepthSweepCalculator(),
                new ScopeFilter(props),
                mock(AuditService.class),
                props
        );
        engine.refreshPositions();

        AtomicBoolean sawEmpty = new AtomicBoolean(false);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(2);

        Thread refresher = Thread.ofVirtual().start(() -> {
            try {
                startLatch.await();
                for (int i = 0; i < 200; i++) {
                    engine.refreshPositions();
                }
            } catch (InterruptedException ignored) {
            } finally {
                doneLatch.countDown();
            }
        });

        Thread reader = Thread.ofVirtual().start(() -> {
            try {
                startLatch.await();
                for (int i = 0; i < 500; i++) {
                    MtmSnapshot snap = engine.evaluateSnapshot();
                    if (snap.positions().isEmpty()) {
                        sawEmpty.set(true);
                        break;
                    }
                }
            } catch (InterruptedException ignored) {
            } finally {
                doneLatch.countDown();
            }
        });

        startLatch.countDown();
        doneLatch.await();
        assertThat(refresher).isNotNull();
        assertThat(reader).isNotNull();
        assertThat(sawEmpty.get()).isFalse();
    }

    @Test
    void directChaseModifiesExistingOrderInPlaceWithoutCancelling() throws Exception {
        Instant now = Instant.now();
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("128.00"), 5000, 3)),
                List.of(new DepthLevel(new BigDecimal("128.50"), 5000, 3)),
                new BigDecimal("128.00"), now
        ));

        // Resting SELL @ 200.00 (above bestBid 128.00)
        String orderId = paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.SELL, OrderType.LIMIT, new BigDecimal("200.00"), 65, "MANUAL"
        ));

        HttpResponse<String> chaseResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + orderId + "/chase"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(chaseResp.statusCode()).isEqualTo(200);

        // Wait until the SAME orderId is COMPLETE (modified in place, NOT cancelled)
        long deadline = System.currentTimeMillis() + 4000L;
        OrderStatus finalStatus = null;
        while (System.currentTimeMillis() < deadline) {
            finalStatus = paperBrokerAdapter.fetchOrder(orderId).map(o -> o.status()).orElse(null);
            if (finalStatus == OrderStatus.COMPLETE) {
                break;
            }
            Thread.sleep(30L);
        }
        assertThat(finalStatus).isEqualTo(OrderStatus.COMPLETE);
    }

    @Test
    void duplicateChaseNowDoesNotStartSecondChaser() throws Exception {
        Instrument inst = paperBrokerAdapter.findInstrument("NIFTY26000CE").orElseThrow();
        String orderId = paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.SELL, OrderType.LIMIT, new BigDecimal("250.00"), 65, "MANUAL"
        ));

        ChaserTask existingTask = chaserService.createTaskForExistingOrder(
                "ORD-" + orderId,
                inst,
                ProductType.NRML,
                ChaserProfile.ENTRY_SELL,
                ExitMode.GRACEFUL,
                65,
                orderId,
                new BigDecimal("250.00"),
                0,
                paperBrokerAdapter
        );
        try {
            HttpResponse<String> resp = http.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + orderId + "/chase"))
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).contains("\"mode\":\"ALREADY_CHASING\"");
            assertThat(resp.body()).contains("\"triggered\":false");
            assertThat(chaserService.findActiveTaskByOrderId(orderId))
                    .isPresent()
                    .get()
                    .isSameAs(existingTask);
        } finally {
            chaserService.cancelByOrderId(orderId, "Test cleanup");
        }
    }

    @Test
    void fetchOrderReturnsCachedOrderWhenKiteHistoryFails() throws Throwable {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-08T04:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        TradeGridProperties props = new TradeGridProperties(
                ExecutionMode.LIVE,
                new TradeGridProperties.KiteProperties("k", "s", "http://localhost:9091", "enc"),
                new TradeGridProperties.MtmProperties(3000L, 500L),
                new TradeGridProperties.StreamProperties(50L),
                new TradeGridProperties.ScopeProperties(List.of("NIFTY")),
                new TradeGridProperties.PaperProperties(500L)
        );
        KiteBrokerAdapter adapter = new KiteBrokerAdapter(
                catalog,
                new ScopeFilter(props),
                props,
                mock(KiteSessionRepository.class),
                new TokenEncryptor(),
                mutableClock
        );

        KiteConnect mockClient = mock(KiteConnect.class);
        when(mockClient.getOrderHistory("KITE-ORD-1")).thenThrow(new KiteException("Rate limit", 429));
        ReflectionTestUtils.setField(adapter, "kiteConnect", mockClient);
        ReflectionTestUtils.setField(adapter, "connected", true);

        BrokerOrder cachedOpen = new BrokerOrder(
                "KITE-ORD-1",
                "NIFTY26000CE",
                Exchange.NFO,
                ProductType.NRML,
                OrderSide.SELL,
                OrderType.LIMIT,
                new BigDecimal("150.00"),
                65,
                0,
                OrderStatus.OPEN,
                "OPEN",
                nowRef.get()
        );
        adapter.ingestRealtimeOrderUpdate(cachedOpen);

        // Advance past the 500ms cache freshness window so fetchOrder queries getOrderHistory
        nowRef.set(nowRef.get().plusSeconds(2));

        Optional<BrokerOrder> resolved = adapter.fetchOrder("KITE-ORD-1");
        assertThat(resolved).isPresent();
        assertThat(resolved.get().orderId()).isEqualTo("KITE-ORD-1");
        assertThat(resolved.get().status()).isEqualTo(OrderStatus.OPEN);
        assertThat(resolved.get().price()).isEqualByComparingTo("150.00");
    }
}
