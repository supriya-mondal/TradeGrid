package com.tradegrid.execution.chaser;

import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.LongStartMode;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

@Component
public class ChaserPriceCalculator {

    public BigDecimal roundToTick(BigDecimal price, BigDecimal tickSize) {
        BigDecimal tick = tickSize != null && tickSize.compareTo(BigDecimal.ZERO) > 0
                ? tickSize
                : new BigDecimal("0.05");
        if (price == null || price.compareTo(tick) <= 0) {
            return tick.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal ticks = price.divide(tick, 0, RoundingMode.HALF_UP);
        BigDecimal rounded = ticks.multiply(tick).setScale(2, RoundingMode.HALF_UP);
        return rounded.compareTo(tick) < 0 ? tick.setScale(2, RoundingMode.HALF_UP) : rounded;
    }

    public BigDecimal extractBestAsk(OrderBookSnapshot depth) {
        if (depth == null) {
            return null;
        }
        List<DepthLevel> asks = depth.asks();
        if (asks != null) {
            for (DepthLevel level : asks) {
                if (level != null && level.quantity() > 0 && level.price() != null
                        && level.price().compareTo(BigDecimal.ZERO) > 0) {
                    return level.price();
                }
            }
        }
        return depth.ltp() != null && depth.ltp().compareTo(BigDecimal.ZERO) > 0 ? depth.ltp() : null;
    }

    public BigDecimal extractBestBid(OrderBookSnapshot depth) {
        if (depth == null) {
            return null;
        }
        List<DepthLevel> bids = depth.bids();
        if (bids != null) {
            for (DepthLevel level : bids) {
                if (level != null && level.quantity() > 0 && level.price() != null
                        && level.price().compareTo(BigDecimal.ZERO) > 0) {
                    return level.price();
                }
            }
        }
        return depth.ltp() != null && depth.ltp().compareTo(BigDecimal.ZERO) > 0 ? depth.ltp() : null;
    }

    public BigDecimal computeShortInitialPrice(
            OrderBookSnapshot depth,
            ChaserConfig config,
            BigDecimal upperCircuit
    ) {
        BigDecimal tick = config.tickSize();
        BigDecimal bestAsk = extractBestAsk(depth);
        if (bestAsk == null) {
            return tick;
        }
        BigDecimal raw = bestAsk.add(tick.multiply(BigDecimal.valueOf(config.shortBufferTicks())));
        return clampUpper(roundToTick(raw, tick), upperCircuit, tick);
    }

    public BigDecimal computeShortSafetyCap(
            BigDecimal bestAsk,
            ChaserConfig config,
            BigDecimal upperCircuit
    ) {
        BigDecimal tick = config.tickSize();
        if (bestAsk == null || bestAsk.compareTo(BigDecimal.ZERO) <= 0) {
            return tick;
        }
        BigDecimal pctPrice = bestAsk.multiply(BigDecimal.ONE.add(config.shortSafetyCapPct()));
        BigDecimal minRupeesPrice = bestAsk.add(config.shortSafetyCapMinRupees());
        BigDecimal target = pctPrice.max(minRupeesPrice);
        return clampUpper(roundToTick(target, tick), upperCircuit, tick);
    }

    public BigDecimal computeLongInitialPrice(OrderBookSnapshot depth, ChaserConfig config) {
        BigDecimal tick = config.tickSize();
        BigDecimal bestBid = extractBestBid(depth);
        if (bestBid == null) {
            return tick;
        }
        if (config.longStartMode() == LongStartMode.MID_PRICE) {
            BigDecimal bestAsk = extractBestAsk(depth);
            if (bestAsk != null && bestAsk.compareTo(bestBid) >= 0) {
                BigDecimal mid = bestBid.add(bestAsk).divide(BigDecimal.valueOf(2), 4, RoundingMode.HALF_UP);
                return roundToTick(mid, tick);
            }
        }
        return roundToTick(bestBid, tick);
    }

    public BigDecimal computeLongNextStepPrice(BigDecimal currentLimitPrice, ChaserConfig config) {
        BigDecimal tick = config.tickSize();
        if (currentLimitPrice == null) {
            return tick;
        }
        BigDecimal stepped = currentLimitPrice.subtract(tick.multiply(BigDecimal.valueOf(config.longStepTicks())));
        return stepped.compareTo(tick) < 0 ? tick.setScale(2, RoundingMode.HALF_UP) : roundToTick(stepped, tick);
    }

    public BigDecimal computeLongAggressivePrice(OrderBookSnapshot depth, ChaserConfig config) {
        BigDecimal tick = config.tickSize();
        BigDecimal bestBid = extractBestBid(depth);
        if (bestBid == null) {
            return tick;
        }
        BigDecimal aggressive = bestBid.subtract(tick.multiply(BigDecimal.valueOf(2)));
        return aggressive.compareTo(tick) < 0 ? tick.setScale(2, RoundingMode.HALF_UP) : roundToTick(aggressive, tick);
    }

    private BigDecimal clampUpper(BigDecimal price, BigDecimal upperCircuit, BigDecimal tick) {
        if (upperCircuit != null && upperCircuit.compareTo(BigDecimal.ZERO) > 0
                && price.compareTo(upperCircuit) > 0) {
            return roundToTick(upperCircuit, tick);
        }
        return price;
    }
}
