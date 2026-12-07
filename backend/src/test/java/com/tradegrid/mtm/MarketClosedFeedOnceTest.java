package com.tradegrid.mtm;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.BrokerAdapter;
import com.tradegrid.broker.BrokerRouter;
import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.config.TradeGridProperties;
import com.tradegrid.domain.ExecutionMode;
import com.tradegrid.domain.FeedSource;
import com.tradegrid.domain.ScopeFilter;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MarketClosedFeedOnceTest {

    // 2026-12-07T12:00:00Z = 17:30 IST (after 15:45 IST market close)
    private static final Clock CLOSED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC);

    @Mock
    private KiteBrokerAdapter kiteBrokerAdapter;
    @Mock
    private BrokerRouter brokerRouter;
    @Mock
    private AuditService auditService;

    @Test
    void marketIndexServiceFetchesOnceDuringClosedHoursUntilRefreshOnceCalled() {
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.LIVE_FEED);
        when(kiteBrokerAdapter.isConnected()).thenReturn(true);
        when(kiteBrokerAdapter.fetchLiveIndexQuotes(anyList())).thenReturn(Map.of(
                "NSE:NIFTY 50",
                new IndexQuote(
                        "NSE:NIFTY 50",
                        "NIFTY 50",
                        new BigDecimal("26100.00"),
                        new BigDecimal("100.00"),
                        new BigDecimal("0.38"),
                        CLOSED_CLOCK.instant()
                )
        ));

        MarketIndexService service = new MarketIndexService(kiteBrokerAdapter, brokerRouter, CLOSED_CLOCK);
        // Constructor ran once -> fetched once
        verify(kiteBrokerAdapter, times(1)).fetchLiveIndexQuotes(anyList());

        // Subsequent scheduled ticks during closed hours must not call Kite again
        service.refreshAndBroadcast();
        service.refreshAndBroadcast();
        verify(kiteBrokerAdapter, times(1)).fetchLiveIndexQuotes(anyList());

        // Manual refreshOnce triggers one more fetch
        service.refreshOnce();
        verify(kiteBrokerAdapter, times(2)).fetchLiveIndexQuotes(anyList());
    }

    @Test
    void realMtmEngineSkipsSyncPollingAndNoOpDirtyFlagDuringClosedHours() {
        BrokerAdapter activeAdapter = mock(BrokerAdapter.class);
        when(activeAdapter.isConnected()).thenReturn(true);
        when(brokerRouter.getMode()).thenReturn(ExecutionMode.LIVE);
        when(brokerRouter.getFeedSource()).thenReturn(FeedSource.LIVE_FEED);
        when(brokerRouter.activeAdapter()).thenReturn(activeAdapter);

        TradeGridProperties props = new TradeGridProperties(
                ExecutionMode.LIVE,
                new TradeGridProperties.KiteProperties("", "", "http://localhost:9091", ""),
                new TradeGridProperties.MtmProperties(3000L, 500L),
                new TradeGridProperties.StreamProperties(50L),
                new TradeGridProperties.ScopeProperties(List.of("NIFTY")),
                new TradeGridProperties.PaperProperties(500L)
        );
        RealMtmEngine engine = new RealMtmEngine(
                CLOSED_CLOCK,
                brokerRouter,
                kiteBrokerAdapter,
                new DepthSweepCalculator(),
                new ScopeFilter(props),
                auditService,
                props
        );

        engine.syncLiveBrokerPositions();
        verify(activeAdapter, never()).fetchOpenPositions();

        // First watchdog call observes marketOpen transition (true -> false) -> marks dirty
        engine.consumeDirty();
        engine.feedWatchdog();
        assertThat(engine.consumeDirty()).isTrue();

        // Subsequent watchdog ticks with no state change must NOT mark dirty
        engine.feedWatchdog();
        engine.feedWatchdog();
        assertThat(engine.consumeDirty()).isFalse();
    }
}
