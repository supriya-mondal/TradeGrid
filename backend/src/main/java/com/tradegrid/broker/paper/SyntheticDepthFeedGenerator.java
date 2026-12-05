package com.tradegrid.broker.paper;

import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OrderBookSnapshot;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class SyntheticDepthFeedGenerator {

    private static final BigDecimal TICK = new BigDecimal("0.05");
    private final Map<Long, BigDecimal> anchorMidPrices = new ConcurrentHashMap<>();

    public void setAnchorPrice(long token, BigDecimal price) {
        if (price != null && price.compareTo(BigDecimal.ZERO) > 0) {
            anchorMidPrices.put(token, roundToTick(price));
        }
    }

    public OrderBookSnapshot nextTick(Instrument instrument, PaperScenario scenario, Instant now) {
        BigDecimal baseMid = anchorMidPrices.computeIfAbsent(
                instrument.token(),
                k -> new BigDecimal("120.00")
        );

        int tickDelta = ThreadLocalRandom.current().nextInt(-2, 3);
        BigDecimal nextMid = baseMid.add(TICK.multiply(BigDecimal.valueOf(tickDelta)));
        if (nextMid.compareTo(new BigDecimal("1.00")) < 0) {
            nextMid = new BigDecimal("1.00");
        }
        nextMid = roundToTick(nextMid);
        anchorMidPrices.put(instrument.token(), nextMid);

        List<DepthLevel> bids = new ArrayList<>(5);
        List<DepthLevel> asks = new ArrayList<>(5);

        int lot = Math.max(1, instrument.lotSize());
        for (int level = 0; level < 5; level++) {
            BigDecimal bidPrice = roundToTick(nextMid.subtract(TICK.multiply(BigDecimal.valueOf(level + 1))));
            if (bidPrice.compareTo(TICK) < 0) {
                bidPrice = TICK;
            }
            BigDecimal askPrice = roundToTick(nextMid.add(TICK.multiply(BigDecimal.valueOf(level + 1))));

            int qty = scenario == PaperScenario.THIN_BOOK
                    ? lot * 2
                    : lot * (8 + level * 4);

            bids.add(new DepthLevel(bidPrice, qty, 2 + level));
            asks.add(new DepthLevel(askPrice, qty, 2 + level));
        }

        if (scenario == PaperScenario.ZERO_ASK) {
            asks = List.of();
        } else if (scenario == PaperScenario.ZERO_BID) {
            bids = List.of();
        }

        return new OrderBookSnapshot(
                instrument.token(),
                instrument.tradingSymbol(),
                List.copyOf(bids),
                List.copyOf(asks),
                nextMid,
                now
        );
    }

    private static BigDecimal roundToTick(BigDecimal price) {
        BigDecimal ticks = price.divide(TICK, 0, RoundingMode.HALF_UP);
        return ticks.multiply(TICK).setScale(2, RoundingMode.HALF_UP);
    }
}
