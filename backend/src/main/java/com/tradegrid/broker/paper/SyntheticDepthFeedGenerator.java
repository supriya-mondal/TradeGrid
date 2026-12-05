package com.tradegrid.broker.paper;

import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.Instrument;
import com.tradegrid.domain.OptionType;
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
    private volatile int maxTickStep = 2;

    public int getMaxTickStep() {
        return maxTickStep;
    }

    public void setMaxTickStep(int step) {
        this.maxTickStep = Math.max(1, Math.min(10, step));
    }

    public void setAnchorPrice(long token, BigDecimal price) {
        if (price != null && price.compareTo(BigDecimal.ZERO) > 0) {
            anchorMidPrices.put(token, roundToTick(price));
        }
    }

    public boolean hasAnchor(long token) {
        return anchorMidPrices.containsKey(token);
    }

    public void clearAnchors() {
        anchorMidPrices.clear();
    }

    public BigDecimal defaultAnchor(Instrument instrument) {
        if (instrument != null && instrument.strike() != null) {
            TradeGridConstants.IndexDerivativeSpec spec = TradeGridConstants.specFor(instrument.underlying());
            if (spec != null) {
                int atm = spec.defaultPaperAtm();
                int step = Math.max(1, spec.strikeStep());
                int strikeInt = instrument.strike().intValue();
                int intrinsic = instrument.optionType() == OptionType.CE
                        ? Math.max(0, atm - strikeInt)
                        : Math.max(0, strikeInt - atm);
                double stepsAway = Math.abs(strikeInt - atm) / (double) step;
                double timeValue = Math.max(5.0, 128.5 - stepsAway * 4.3);
                return roundToTick(BigDecimal.valueOf(intrinsic + timeValue));
            }
        }
        return new BigDecimal("120.00");
    }

    public OrderBookSnapshot peekSnapshot(Instrument instrument, PaperScenario scenario, Instant now) {
        BigDecimal mid = anchorMidPrices.computeIfAbsent(
                instrument.token(),
                k -> defaultAnchor(instrument)
        );
        return buildSnapshot(instrument, mid, scenario, now);
    }

    public OrderBookSnapshot nextTick(Instrument instrument, PaperScenario scenario, Instant now) {
        BigDecimal baseMid = anchorMidPrices.computeIfAbsent(
                instrument.token(),
                k -> defaultAnchor(instrument)
        );

        int step = maxTickStep;
        int tickDelta = ThreadLocalRandom.current().nextInt(-step, step + 1);
        BigDecimal nextMid = baseMid.add(TICK.multiply(BigDecimal.valueOf(tickDelta)));
        if (nextMid.compareTo(new BigDecimal("1.00")) < 0) {
            nextMid = new BigDecimal("1.00");
        }
        nextMid = roundToTick(nextMid);
        anchorMidPrices.put(instrument.token(), nextMid);

        return buildSnapshot(instrument, nextMid, scenario, now);
    }

    private static OrderBookSnapshot buildSnapshot(
            Instrument instrument,
            BigDecimal mid,
            PaperScenario scenario,
            Instant now
    ) {
        List<DepthLevel> bids = new ArrayList<>(5);
        List<DepthLevel> asks = new ArrayList<>(5);

        int lot = Math.max(1, instrument.lotSize());
        for (int level = 0; level < 5; level++) {
            BigDecimal bidPrice = roundToTick(mid.subtract(TICK.multiply(BigDecimal.valueOf(level + 1))));
            if (bidPrice.compareTo(TICK) < 0) {
                bidPrice = TICK;
            }
            BigDecimal askPrice = roundToTick(mid.add(TICK.multiply(BigDecimal.valueOf(level + 1))));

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
                mid,
                now
        );
    }

    private static BigDecimal roundToTick(BigDecimal price) {
        BigDecimal ticks = price.divide(TICK, 0, RoundingMode.HALF_UP);
        return ticks.multiply(TICK).setScale(2, RoundingMode.HALF_UP);
    }
}
