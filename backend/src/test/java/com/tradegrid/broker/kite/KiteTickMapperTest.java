package com.tradegrid.broker.kite;

import com.tradegrid.domain.OrderBookSnapshot;
import com.zerodhatech.models.Depth;
import com.zerodhatech.models.Tick;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KiteTickMapperTest {

    @Test
    void mapsKiteTickWith5LevelBidsAndAsksToOrderBookSnapshot() {
        Tick tick = new Tick();
        tick.setInstrumentToken(100001L);
        tick.setLastTradedPrice(145.50);

        ArrayList<Depth> buys = new ArrayList<>();
        ArrayList<Depth> sells = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Depth b = new Depth();
            b.setPrice(145.00 - (i * 0.05));
            b.setQuantity(75 * (i + 1));
            b.setOrders(i + 2);
            buys.add(b);

            Depth s = new Depth();
            s.setPrice(146.00 + (i * 0.05));
            s.setQuantity(150 * (i + 1));
            s.setOrders(i + 3);
            sells.add(s);
        }

        Map<String, ArrayList<Depth>> depthMap = new HashMap<>();
        depthMap.put("buy", buys);
        depthMap.put("sell", sells);
        tick.setMarketDepth(depthMap);

        Instant now = Instant.parse("2026-12-04T09:15:00Z");
        OrderBookSnapshot snap = KiteTickMapper.toOrderBookSnapshot(
                tick,
                Map.of(100001L, "NIFTY26000CE"),
                now
        );

        assertThat(snap.instrumentToken()).isEqualTo(100001L);
        assertThat(snap.tradingSymbol()).isEqualTo("NIFTY26000CE");
        assertThat(snap.ltp()).isEqualByComparingTo("145.50");
        assertThat(snap.bids()).hasSize(5);
        assertThat(snap.asks()).hasSize(5);
        assertThat(snap.bids().get(0).price()).isEqualByComparingTo("145.00");
        assertThat(snap.bids().get(0).quantity()).isEqualTo(75);
        assertThat(snap.asks().get(4).price()).isEqualByComparingTo("146.20");
        assertThat(snap.asks().get(4).quantity()).isEqualTo(750);
    }
}
