package com.tradegrid.api;

import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.DefaultInstrumentCatalog;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.mtm.RealMtmEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InstrumentQuotesLiveFallbackTest {

    @Mock
    private KiteBrokerAdapter kiteBrokerAdapter;
    @Mock
    private RealMtmEngine realMtmEngine;
    @Mock
    private BrokerRouter brokerRouter;
    @Mock
    private PaperBrokerAdapter paperBrokerAdapter;

    @Test
    void quotesFetchesLiveOptionQuotesWhenDepthNotCachedYetAndCachesResult() {
        DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        Instrument nifty26000Ce = catalog.findBySymbol("NIFTY26000CE").orElseThrow();

        TradeGridProperties props = new TradeGridProperties(
                ExecutionMode.PAPER,
                new TradeGridProperties.KiteProperties("", "", "http://localhost:9091", ""),
                new TradeGridProperties.MtmProperties(3000L, 500L),
                new TradeGridProperties.StreamProperties(50L),
                new TradeGridProperties.ScopeProperties(List.of("NIFTY")),
                new TradeGridProperties.PaperProperties(500L)
        );
        Clock clock = Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC);

        when(brokerRouter.getMode()).thenReturn(ExecutionMode.PAPER);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.LIVE_FEED);
        when(kiteBrokerAdapter.isConnected()).thenReturn(true);

        OrderBookSnapshot liveSnap = new OrderBookSnapshot(
                nifty26000Ce.token(),
                "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("127.50"), 650, 2)),
                List.of(new DepthLevel(new BigDecimal("128.00"), 650, 2)),
                new BigDecimal("127.80"),
                clock.instant()
        );

        AtomicReference<OrderBookSnapshot> cached = new AtomicReference<>();
        when(realMtmEngine.getLatestDepth(nifty26000Ce.token()))
                .thenAnswer(inv -> Optional.ofNullable(cached.get()));
        org.mockito.Mockito.doAnswer(inv -> {
            cached.set(inv.getArgument(0));
            return null;
        }).when(realMtmEngine).onDepthUpdate(org.mockito.ArgumentMatchers.any());
        when(kiteBrokerAdapter.fetchLiveOptionQuotes(anyList()))
                .thenReturn(Map.of("NIFTY26000CE", liveSnap));

        InstrumentController controller = new InstrumentController(
                catalog, props, kiteBrokerAdapter, realMtmEngine, brokerRouter, paperBrokerAdapter, clock
        );

        List<InstrumentController.InstrumentQuoteItem> first = controller.quotes(List.of("NIFTY26000CE"));
        assertThat(first).hasSize(1);
        assertThat(first.get(0).ltp()).isEqualByComparingTo("127.80");
        assertThat(first.get(0).bestBid()).isEqualByComparingTo("127.50");
        assertThat(first.get(0).bestAsk()).isEqualByComparingTo("128.00");

        verify(kiteBrokerAdapter, times(1)).subscribeDepth(Set.of(nifty26000Ce.token()));
        verify(kiteBrokerAdapter, times(1)).fetchLiveOptionQuotes(anyList());

        // Second call hits cached depth without calling fetchLiveOptionQuotes again
        List<InstrumentController.InstrumentQuoteItem> second = controller.quotes(List.of("NIFTY26000CE"));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).ltp()).isEqualByComparingTo("127.80");
        verify(kiteBrokerAdapter, times(1)).fetchLiveOptionQuotes(anyList());
    }

    @Test
    void quotesInSimulatorModeSubscribesTokensForLiveSyntheticTicks() {
        DefaultInstrumentCatalog catalog = new DefaultInstrumentCatalog();
        Instrument nifty26000Ce = catalog.findBySymbol("NIFTY26000CE").orElseThrow();

        TradeGridProperties props = new TradeGridProperties(
                ExecutionMode.PAPER,
                new TradeGridProperties.KiteProperties("", "", "http://localhost:9091", ""),
                new TradeGridProperties.MtmProperties(3000L, 500L),
                new TradeGridProperties.StreamProperties(50L),
                new TradeGridProperties.ScopeProperties(List.of("NIFTY")),
                new TradeGridProperties.PaperProperties(500L)
        );
        Clock clock = Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC);

        when(brokerRouter.getMode()).thenReturn(ExecutionMode.PAPER);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.SIMULATOR);
        OrderBookSnapshot simSnap = new OrderBookSnapshot(
                nifty26000Ce.token(),
                "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("128.00"), 650, 2)),
                List.of(new DepthLevel(new BigDecimal("128.50"), 650, 2)),
                new BigDecimal("128.25"),
                clock.instant()
        );
        when(realMtmEngine.getLatestDepth(nifty26000Ce.token())).thenReturn(Optional.empty());
        when(paperBrokerAdapter.getOrInitQuote(nifty26000Ce)).thenReturn(simSnap);

        InstrumentController controller = new InstrumentController(
                catalog, props, kiteBrokerAdapter, realMtmEngine, brokerRouter, paperBrokerAdapter, clock
        );

        List<InstrumentController.InstrumentQuoteItem> res = controller.quotes(List.of("NIFTY26000CE"));
        assertThat(res).hasSize(1);
        assertThat(res.get(0).ltp()).isEqualByComparingTo("128.25");
        verify(paperBrokerAdapter, times(1)).subscribeDepth(Set.of(nifty26000Ce.token()));
    }
}
